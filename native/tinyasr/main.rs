// SPDX-License-Identifier: GPL-3.0-or-later
// Shared executable: little-endian mono PCM16 on stdin, timestamped JSON or plain text on stdout.
use std::{
    env, fs,
    io::{self, Read},
    path::Path,
};
use tinyasr::{Models, SAMPLE_RATE, Transcription, Word};

const SECOND: usize = SAMPLE_RATE as usize * 2;
const WINDOW: usize = 300 * SECOND;

fn floats(bytes: &[u8]) -> Vec<f32> {
    bytes
        .chunks_exact(2)
        .map(|x| i16::from_le_bytes([x[0], x[1]]) as f32 / 32768.)
        .collect()
}

fn identify(dir: &Path, pcm: &[u8]) -> Result<String, String> {
    let read = |file| fs::read(dir.join(file)).map_err(|_| format!("missing {file}"));
    let mut lid = tinyasr::lid::Model::from_bytes(&read("tinylid.bin")?)?;
    lid.set_vad(&read("silero_vad.onnx")?)?;
    let mut available = Vec::new();
    if dir.join("zh.tzf").is_file() {
        available.push("zh");
    }
    if dir.join("en-ru-uk.tzf").is_file() {
        available.push("en");
    }
    if available.is_empty() {
        return Err("install a language: tinyasr download zh|en".into());
    }
    for block in pcm.chunks(60 * SECOND) {
        if let Some((lang, _)) = lid.detect(&floats(block), &available) {
            return Ok(lang);
        }
    }
    Ok(available[0].into())
}

fn quoted(text: &str) -> String {
    use std::fmt::Write;
    let mut out = String::from("\"");
    for ch in text.chars() {
        match ch {
            '"' | '\\' => {
                out.push('\\');
                out.push(ch);
            }
            '\x00'..='\x1f' => write!(out, "\\u{:04x}", ch as u32).unwrap(),
            _ => out.push(ch),
        }
    }
    out.push('"');
    out
}

fn emit(words: Vec<Word>, offset: f64, lang: &str, json: bool, first: &mut bool) {
    let Some(start) = words.first().map(|w| w.start) else {
        return;
    };
    let end = words.last().unwrap().end;
    let mut text = String::new();
    for word in words {
        if !word.join && !text.is_empty() && !text.ends_with('\n') {
            text.push(' ');
        }
        text.push_str(&word.text);
    }
    if text.trim().is_empty() {
        return;
    }
    if json {
        let comma = if *first { "" } else { "," };
        print!(
            r#"{comma}{{"start":{:.3},"end":{:.3},"lang":"{lang}","text":{}}}"#,
            offset + start as f64,
            offset + end as f64,
            quoted(text.trim())
        );
    } else {
        println!("{}", text.trim());
    }
    *first = false;
}

fn run() -> Result<(), String> {
    let args: Vec<_> = env::args().collect();
    if !(args.len() == 3 || args.len() == 4 && args[3] == "--json")
        || !matches!(args[2].as_str(), "zh" | "en" | "auto")
    {
        return Err("usage: libtinyasr.so MODEL_DIR zh|en|auto [--json] < audio.s16le".into());
    }
    let dir = Path::new(&args[1]);
    let json = args.len() == 4;
    let mut reader = io::stdin().lock();
    let mut offset = 0.;
    let mut first = true;
    if json {
        print!("[");
    }
    loop {
        let mut pcm = Vec::with_capacity(WINDOW);
        reader
            .by_ref()
            .take(WINDOW as u64)
            .read_to_end(&mut pcm)
            .map_err(|e| e.to_string())?;
        if pcm.is_empty() {
            break;
        }
        if pcm.len() % 2 != 0 {
            return Err("incomplete PCM sample".into());
        }
        let lang = if args[2] == "auto" {
            identify(dir, &pcm)?
        } else {
            args[2].clone()
        };
        let model = if lang == "zh" {
            "zh.tzf"
        } else {
            "en-ru-uk.tzf"
        };
        let mut models = Models::load_file(dir.join(model), dir.join("silero_vad.onnx"))?;
        let para = dir.join("tinypar.tpar");
        if para.is_file() {
            models.set_para_file(Some(&para))?;
        }
        models.set_threads(4);
        let mut session = Transcription::new(&models, &lang, tinyasr::DEFAULT_BEAM)?;
        for block in pcm.chunks(SECOND) {
            session.push(&floats(block));
            for words in session.by_ref() {
                emit(words, offset, &lang, json, &mut first);
            }
        }
        session.finish();
        for words in session {
            emit(words, offset, &lang, json, &mut first);
        }
        offset += pcm.len() as f64 / SECOND as f64;
        if pcm.len() < WINDOW {
            break;
        }
    }
    if offset == 0. {
        return Err("empty PCM input".into());
    }
    if json {
        println!("]");
    }
    Ok(())
}

fn main() {
    if let Err(error) = run() {
        eprintln!("tinyasr: {error}");
        std::process::exit(1);
    }
}
