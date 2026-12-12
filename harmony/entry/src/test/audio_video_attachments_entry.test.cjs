// Entry-level regression tests for HarmonyOS video/audio attachments:
// - ChatAttachmentIO MIME mapping, streaming sandbox import, 15 MB oversize rejection, cleanup
// - ChatComposerSession PhotoViewPicker (IMAGE_VIDEO_TYPE), DocumentViewPicker audio/video routing,
//   dual-layer send gate & 8 MB cloud/Mac relay limit.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
const { loadChatComposerSession } = require('./chat_composer_fixture.cjs');

const ioSource = ts.transpileModule(fs.readFileSync(
  path.resolve(__dirname, '../main/ets/platform_impl/chat/ChatAttachmentIO.ets'), 'utf8'), {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
}).outputText;

function makeAttachmentIo(files = {}) {
  const written = new Map();
  const unlinked = [];
  const closed = [];
  const fileIo = {
    OpenMode: { READ_ONLY: 1, READ_WRITE: 2, CREATE: 4, TRUNC: 8 },
    mkdirSync: () => {},
    openSync: (uri, mode) => {
      if ((mode & 4) !== 0) {
        written.set(uri, []);
        return { fd: `w:${uri}` };
      }
      if (files[uri] instanceof Error) throw files[uri];
      if (files[uri] !== undefined) return { fd: `r:${uri}` };
      const stripped = uri.startsWith('file:///') ? uri.substring(7) : uri;
      if (written.has(stripped)) return { fd: `r:${stripped}` };
      throw new Error(`ENOENT: ${uri}`);
    },
    statSync: fd => {
      const key = String(fd).slice(2);
      if (written.has(key)) {
        const total = written.get(key).reduce((a, b) => a + b.byteLength, 0);
        return { size: total };
      }
      const val = files[key];
      return { size: typeof val === 'number' ? val : Buffer.byteLength(val) };
    },
    readSync: (fd, buffer, opts) => {
      const key = String(fd).slice(2);
      const src = written.has(key) ? Buffer.concat(written.get(key)) : Buffer.from(files[key]);
      const off = opts?.offset ?? 0;
      if (off >= src.length) return 0;
      const take = Math.min(src.length - off, opts?.length ?? buffer.byteLength);
      new Uint8Array(buffer, 0, take).set(src.subarray(off, off + take));
      return take;
    },
    writeSync: (fd, arrayBuffer) => {
      const key = String(fd).slice(2);
      written.get(key).push(Buffer.from(new Uint8Array(arrayBuffer).slice()));
      return arrayBuffer.byteLength;
    },
    unlinkSync: p => { unlinked.push(p); written.delete(p); },
    closeSync: file => closed.push(file.fd),
  };
  const util = { Base64Helper: class { encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); } } };
  const io = {};
  new Function('exports', 'require', ioSource)(io, name => {
    if (name === '@kit.CoreFileKit') return { fileIo };
    if (name === '@kit.ArkTS') return { util };
    throw new Error(`Unexpected dependency: ${name}`);
  });
  return { io, written, unlinked, closed, util, fileIo };
}

test('ChatAttachmentIO rejects a truncated source and removes the partial copy with both handles closed', () => {
  const uri = 'file://docs/changed.mp4';
  const f = makeAttachmentIo({ [uri]: Buffer.from('prefix') });
  f.fileIo.statSync = () => ({ size: 2048 });
  assert.throws(() => f.io.importMediaUriToSandbox(uri, 'video', 'changed.mp4', 'video/mp4', '/files'), /不完整/);
  assert.equal(f.written.size, 0);
  assert.equal(f.unlinked.length, 1);
  assert.deepEqual(f.closed, ['w:' + f.unlinked[0], 'r:' + uri]);
  assert.throws(() => f.io.readUriBytes(uri), /不完整/);
});

test('ChatAttachmentIO: video/audio MIME mapping + sandbox streaming import + 15 MB pre-check rejection', () => {
  const { io, written, unlinked } = makeAttachmentIo({
    'file://media/clip.mov': Buffer.from('fake-mov-data'),
    'file://docs/voice.m4a': Buffer.from('fake-m4a-data'),
    'file://media/huge.mp4': 16 * 1024 * 1024,
  });

  assert.equal(io.mimeByName('clip.mov'), 'video/quicktime');
  assert.equal(io.mimeByName('demo.mp4'), 'video/mp4');
  assert.equal(io.mimeByName('voice.m4a'), 'audio/mp4');
  assert.equal(io.mimeByName('song.mp3'), 'audio/mpeg');
  assert.equal(io.mimeByName('memo.wav'), 'audio/wav');
  assert.equal(io.mimeByName('talk.ogg'), 'audio/ogg');
  assert.equal(io.mimeByName('hi.flac'), 'audio/flac');

  const importedVideo = io.importMediaUriToSandbox(
    'file://media/clip.mov', 'video', 'clip.mov', 'video/quicktime', '/sandbox/files',
  );
  assert.ok(importedVideo.url.startsWith('file:///sandbox/files/amberagent/chat-media/'));
  assert.equal(importedVideo.fileSizeBytes, Buffer.byteLength('fake-mov-data'));
  assert.equal(written.size, 1);
  assert.equal(io.checkLocalMediaReadable(importedVideo.url, 'video'), importedVideo.fileSizeBytes);

  const importedAudio = io.importMediaUriToSandbox(
    'file://docs/voice.m4a', 'audio', 'voice.m4a', 'audio/mp4', '/sandbox/files',
  );
  assert.ok(importedAudio.url.startsWith('file:///sandbox/files/amberagent/chat-media/'));
  assert.equal(importedAudio.mime, 'audio/mp4');

  // 16 MB video rejected BEFORE allocating/writing
  assert.throws(
    () => io.importMediaUriToSandbox('file://media/huge.mp4', 'video', 'huge.mp4', 'video/mp4', '/sandbox/files'),
    /15 MB/,
  );
  assert.equal(unlinked.length, 0);
});

test('ChatComposerSession: PhotoViewPicker uses IMAGE_VIDEO_TYPE and routes videos to pendingMedia, DocumentViewPicker routes audio/video/doc', async () => {
  const { io, util } = makeAttachmentIo({
    'file://media/demo.mp4': Buffer.from('video-bytes'),
    'file://docs/audio.mp3': Buffer.from('audio-bytes'),
    'file://docs/readme.txt': Buffer.from('text-bytes'),
  });
  let photoSelectOpts = null;
  const Composer = loadChatComposerSession({
    MAX_LOCAL_MEDIA_BYTES: 15 * 1024 * 1024,
    AMBER_RELAY_MAX_BYTES: 8 * 1024 * 1024,
    formatMediaSizeMb: bytes => (bytes / (1024 * 1024)).toFixed(1),
  }, {
    photoAccessHelper: {
      PhotoViewMIMETypes: { IMAGE_VIDEO_TYPE: '*/*' },
      PhotoSelectOptions: class {},
      PhotoViewPicker: class {
        select(opts) {
          photoSelectOpts = opts;
          return Promise.resolve({ photoUris: ['file://media/pic.jpg', 'file://media/demo.mp4'] });
        }
      },
    },
    picker: {
      DocumentSelectOptions: class {},
      DocumentViewPicker: class {
        select() {
          return Promise.resolve(['file://docs/audio.mp3', 'file://docs/readme.txt']);
        }
      },
    },
    mediaMetadata: {
      extractMediaMetadata: async (_path, kind) => kind === 'video'
        ? { durationSeconds: 12.5, thumbnailPath: 'file:///sandbox/files/thumb.jpg' }
        : { durationSeconds: 42 },
    },
    util,
    attachmentIO: io,
  });

  const errors = [];
  const composer = new Composer();
  composer.start({
    error: msg => errors.push(msg),
    abilityContext: () => ({ filesDir: '/sandbox/files' }),
  });

  composer.pickImages();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(photoSelectOpts.MIMEType, '*/*');
  assert.equal(composer.pendingImages.length, 1);
  assert.equal(composer.pendingMedia.length, 1);
  assert.equal(composer.pendingMedia[0].kind, 'video');
  assert.equal(composer.pendingMedia[0].durationSeconds, 12.5);
  assert.equal(composer.pendingMedia[0].thumbnailPath, 'file:///sandbox/files/thumb.jpg');

  await composer.pickFiles();
  assert.equal(composer.pendingMedia.length, 2);
  assert.equal(composer.pendingMedia[1].kind, 'audio');
  assert.equal(composer.pendingMedia[1].durationSeconds, 42);
  assert.equal(composer.pendingDocs.length, 1);
  assert.equal(composer.pendingDocs[0].fileName, 'readme.txt');
  assert.deepEqual(errors, []);
});

test('ChatComposerSession: cloud/Mac enforces 8 MB per item and 4 media before upload, preserving the draft', async () => {
  const { io, util } = makeAttachmentIo({});
  const Composer = loadChatComposerSession({
    MAX_LOCAL_MEDIA_BYTES: 15 * 1024 * 1024,
    AMBER_RELAY_MAX_BYTES: 8 * 1024 * 1024,
    MAX_MEDIA_ATTACHMENTS_PER_MESSAGE: 4,
    estimateBase64DecodedBytes: value => Buffer.byteLength(value, 'base64'),
    formatMediaSizeMb: bytes => (bytes / (1024 * 1024)).toFixed(1),
    appendSmartUiContinuation: text => text,
    isExplicitSmartUiContinuation: () => false,
    buildLocalReplyToFromDraft: () => undefined,
  }, { util, attachmentIO: io });

  const errors = [];
  let submitted = false;
  const composer = new Composer();
  composer.start({
    currentConversation: () => ({ id: 'conv-1', messageNodes: [] }),
    isSending: () => false,
    error: msg => errors.push(msg),
    captureContinuation: () => null,
    continuationAvailable: () => false,
    continuationCurrent: () => true,
    dismissKeyboard: () => {},
    cloudDialogue: () => ({
      switchingMode: false,
      isActiveMode: () => true,
      followupTargetWorkItemId: '',
      submitComposerText: async () => { submitted = true; return true; },
    }),
  });
  composer.inputText = '请分析这个视频';
  composer.pendingMedia = [{
    kind: 'video',
    url: 'file:///sandbox/files/large.mp4',
    fileName: 'large.mp4',
    mime: 'video/mp4',
    fileSizeBytes: 10 * 1024 * 1024,
  }];

  await composer.send();
  assert.equal(submitted, false);
  assert.equal(composer.inputText, '请分析这个视频');
  assert.equal(composer.pendingMedia.length, 1);
  assert.match(errors[0] ?? '', /云端\/Mac 模式单次附件上限为 8 MB（当前 10\.0 MB），请压缩或切换本机模型发送。/);

  composer.pendingMedia = Array.from({ length: 5 }, (_, i) => ({
    kind: 'audio', url: 'data:audio/mpeg;base64,QUJD', mime: 'audio/mpeg', fileName: i + '.mp3', fileSizeBytes: 3,
  }));
  await composer.send();
  assert.equal(submitted, false);
  assert.equal(composer.pendingMedia.length, 5);
  assert.match(errors.at(-1), /最多发送 4 个媒体附件/);
});
