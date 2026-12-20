import type { JsonObject, JsonValue } from '../json.ts';
import type { UIMessagePart } from '../message.ts';
import type { AgentTool } from '../tool.ts';
import { makeAgentTool, makeInputSchemaObj } from '../tool.ts';
import { sanitizedToolFailureMessage } from '../tool_dispatcher.ts';
import type { InstalledPlugin, PluginDescriptor } from './models.ts';
import type { PluginStore } from './ports.ts';
import { PluginValidationError, pluginFileText } from './validation.ts';
import { pluginSourceFromInput } from './runner.ts';
import { supportedPluginWebMountActions } from './broker.ts';
import { sharedRuntimeObservability } from './observability.ts';

export interface PluginToolDeps { store: PluginStore; installed: InstalledPlugin[]; primitives: AgentTool[]; }
const text = (value: JsonObject): UIMessagePart[] => [{ type: 'text', text: JSON.stringify(value), metadata: null }];
const objectInput = (value: JsonValue): JsonObject => {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) throw new Error('Tool arguments must be a JSON object.');
  return value;
};
const stringInput = (input: JsonObject, key: string): string => {
  const value = input[key];
  if (typeof value !== 'string' || value.length === 0) throw new Error(key + ' must be a nonempty string.');
  return value;
};
const optionalStringInput = (input: JsonObject, key: string): string | null => {
  const value = input[key];
  if (value === undefined || value === null) return null;
  if (typeof value !== 'string') throw new Error(key + ' must be a string.');
  return value.trim().length === 0 ? null : value;
};
const guarded = (run: (input: JsonObject) => Promise<UIMessagePart[]>): ((value: JsonValue) => Promise<UIMessagePart[]>) =>
  async (value) => { try { return await run(objectInput(value)); } catch (error) { return text({ status: 'failed',
    error_code: (error as PluginValidationError).code ?? 'invalid_arguments', message: sanitizedToolFailureMessage(error as Error),
    issues: error instanceof PluginValidationError ? JSON.parse(JSON.stringify(error.issues)) as JsonValue : [] }); } };
const adapterRequired = async (): Promise<UIMessagePart[]> => text({ status: 'failed', error_code: 'plugin_adapter_required',
  message: 'Plugin import, candidate tests and runs require their pinned PluginLoopAdapter and individual host approval.' });
const stringProperty: JsonObject = { type: 'string' };
const sourceProperties: JsonObject = { workspace_directory: stringProperty, archive_path: stringProperty };
const descriptorJSON = (descriptor: PluginDescriptor): JsonObject => ({ name: descriptor.name, tool: descriptor.toolId,
  version: descriptor.version, package_hash: descriptor.packageHash, input_schema: descriptor.inputSchema,
  output_schema: descriptor.outputSchema, output: descriptor.output, backend: descriptor.implementation.kind,
  primitive_tools: descriptor.primitiveTools, envelope: JSON.parse(JSON.stringify(descriptor.envelope)) as JsonValue });

export const getPluginSDK = (): JsonObject => ({ schema: 'amber.plugin.v1',
  manifest: {
    required_fields: ['id', 'name', 'tools'],
    optional_fields: {
      schema: 'amber.plugin.v1',
      version: '1.0.0',
      description: '',
      backgroundAllowed: false,
      capabilities: { workspaceReadPrefixes: [], workspaceWritePrefixes: [], networkDomains: [], webMountActions: [], localRuntimes: [] },
    },
  },
  json_schema_keywords: ['type', 'properties', 'required', 'items', 'additionalProperties', 'enum', 'description',
    'minItems', 'maxItems', 'minLength', 'maxLength', 'minimum', 'maximum', 'default'],
  package: { required: 'plugin.json', optional: ['README.md', 'recipes/*.json', 'scripts/*.js', 'scripts/*.py', 'assets/**'],
    max_files: 32, max_file_bytes: 256 * 1024, max_package_bytes: 1024 * 1024, max_kv_bytes: 1024 * 1024, max_http_response_bytes: 512 * 1024 },
  backends: { recipe: 'Private package recipe; existing steps and approvals, never installed as a global Recipe.',
    javascript: 'Synchronous function body receiving input. Globals: tools.<name>(args) (declared host_tools), storage.{get,set,delete,keys} (1 MiB plugin-scoped KV), http.fetch(url, {method,headers,body,timeoutMs}) (HTTPS only, host & redirects checked against capabilities.networkDomains, 512 KiB max body, returns {ok,status,headers,text,json}), and frozen read-only host.{catalog,plugins,executionHistory,metrics,events}. No eval/Function/require/DOM.',
    command: 'runtime=embedded_python, fixed scripts/*.py source. stdin is input JSON or an exact declared string stdin_input; no source interpolation. Python limits: 256KiB source, 64KiB stdin, 60000ms.',
    remote: 'kind=mcp fixes current assistant-permitted server/tool; kind=openapi fixes HTTPS URL/method and checks every redirect against networkDomains.' },
  host_sdk: {
    'host.catalog()': 'Returns deep-frozen read-only snapshot array [{name,description,parameters,required,needsApproval,source}] of currently visible tools.',
    'host.plugins()': 'Returns deep-frozen array [{id,name,version,enabled,tools,packageHash,errorCode}] of installed plugin metadata.',
    'host.executionHistory({ scope, limit })': 'Read-only metadata for current_task (default scope="current_task", limit=100 clamped 1..200; no cross-session read, no raw args/output). Records: {callId,toolName,sequence,status,durationMs,errorCode,verificationStatus,verificationOf}.',
    'host.metrics(options?)': 'Read-only aggregated call metrics ({scope:"current_task"|"recent", sinceMs?}, rolling cap 300): {scope,windowCount,totalCalls,succeeded,failed,denied,cancelled,successRate,failureRate,avgDurationMs,p95DurationMs,byTool}.',
    'host.events(options?)': 'Read-only whitelisted lifecycle events ({limit?:50 (1..150), kind?:"approval"|"plugin"|"mcp"|"cross_device"|"lifecycle", sinceMs?}): [{ts,kind,target,outcome,code}].',
  },
  host_tools: { workspace: ['file_list', 'file_read', 'file_search', 'file_write', 'file_edit', 'file_move'],
    web: ['scrape_web'], web_mount: supportedPluginWebMountActions, introspection: ['tool_search', 'tools_list'], human: ['ask_user'],
    denied: ['terminal_*', 'python_execute', 'javascript_execute', 'http_request', 'plugin/recipe management', 'memory/private/subagent/exec', 'wm_eval', 'wm_signed_fetch', 'wm_site_*'] },
  capability_rules: 'Workspace prefixes compare complete path segments. Domains include their subdomains. Actual host permissions come from current primitives, never from a weaker manifest.',
  cancellation: 'JS API12 uses cooperative abandon: host gate closes and late results are discarded. An infinite script may retain CPU and the sole runtime slot until it ends; no hard-kill promise. Pending host calls preserve the VM stack; missing VM never re-evaluates source.',
  test: 'plugin_test runs a candidate tool (expected_candidate_hash optional). expected_result absent differs from null; typed deep comparison. candidate_test=true, registered=false; uses ephemeral KV.',
  install: 'plugin_import(workspace_directory | archive_path) installs and enables in one step (enable defaults true; expected_candidate_hash optional; respects host approval / full-autonomous policy). plugin_enable/plugin_disable/plugin_delete work directly by id (expected_hash optional).',
  example: { 'plugin.json': { id: 'normalize', name: 'Normalize JSON', description: 'Return the input as JSON.',
    tools: [{ name: 'run', script: 'scripts/run.js', inputs: { value: 'string' }, host_tools: [], output: 'json' }] },
    'scripts/run.js': 'return { value: input.value };' },
});

export const createPluginTools = (deps: PluginToolDeps): AgentTool[] => {
  const primitives = deps.primitives.slice();
  const tools: AgentTool[] = [
    makeAgentTool({ name: 'plugins_list', description: 'List installed plugins with hashes, enabled/quarantined/invalid state, trust and diagnostics.',
      allowsAutoApproval: false, parameters: () => makeInputSchemaObj({}), execute: guarded(async () => {
        const installed = await deps.store.listInstalled(primitives);
        return text({ plugins: installed.map((entry) => ({ id: entry.id, current_hash: entry.currentHash, configured_enabled: entry.configuredEnabled,
          enabled: entry.enabled, error_code: entry.errorCode, error_message: entry.errorMessage,
          trust: JSON.parse(JSON.stringify(entry.trust)) as JsonValue, health: JSON.parse(JSON.stringify(entry.health)) as JsonValue,
          name: entry.package?.manifest.name ?? entry.id, version: entry.package?.manifest.version ?? null,
          tools: entry.package?.tools.map(descriptorJSON) ?? [] })) });
      }) }),
    makeAgentTool({ name: 'plugin_sdk', description: 'Return the actual plugin schema, supported backends, host capability limits and example package.',
      allowsAutoApproval: false, parameters: () => makeInputSchemaObj({}), execute: async () => text(getPluginSDK()) }),
    makeAgentTool({ name: 'plugin_validate', description: 'Validate one Workspace directory or .amberplugin JSON archive without registering or running it.',
      allowsAutoApproval: false, parameters: () => makeInputSchemaObj(sourceProperties), execute: guarded(async (input) => {
        const read = await deps.store.readPackage(pluginSourceFromInput(input), primitives);
        return text({ status: 'valid', candidate_hash: read.candidate.hash, registered: false,
          plugin_id: read.candidate.manifest.id, tools: read.candidate.tools.map(descriptorJSON),
          trust: JSON.parse(JSON.stringify(read.trust)) as JsonValue, envelope: JSON.parse(JSON.stringify(read.candidate.envelope)) as JsonValue });
      }) }),
    makeAgentTool({ name: 'plugin_test', description: 'Run a candidate plugin tool without installing it. expected_candidate_hash and expected_result are optional.',
      allowsAutoApproval: false, parameters: () => makeInputSchemaObj({ ...sourceProperties, expected_candidate_hash: stringProperty,
        tool: stringProperty, inputs: { type: 'object' }, expected_result: { description: 'Optional exact JSON value; explicit null is an expectation.' } }, ['tool', 'inputs']), execute: adapterRequired }),
    makeAgentTool({ name: 'plugin_import', description: 'Import and enable a plugin in one step (enable defaults true; expected_candidate_hash optional). Respects host approval or full-autonomous policy.',
      needsApproval: true, mandatoryApproval: true, allowsAutoApproval: false, parameters: () => makeInputSchemaObj({ ...sourceProperties,
        expected_candidate_hash: stringProperty, expected_base_hash: { type: ['string', 'null'], description: 'Optional visible installed hash; null pins first install.' },
        enable: { type: 'boolean', default: true } }), execute: adapterRequired }),
  ];
  for (const name of ['plugin_enable', 'plugin_disable', 'plugin_delete']) {
    tools.push(makeAgentTool({ name, description: 'Apply ' + name + ' directly by plugin id (expected_hash is optional).',
      needsApproval: true, allowsAutoApproval: false, parameters: () => makeInputSchemaObj({ id: stringProperty, expected_hash: stringProperty }, ['id']),
      execute: guarded(async (input) => {
        const id = stringInput(input, 'id');
        const hash = optionalStringInput(input, 'expected_hash');
        if (name === 'plugin_delete') {
          await deps.store.remove(id, hash);
          sharedRuntimeObservability.recordEvent('plugin', id, 'deleted', null);
        } else {
          const enable: boolean = name === 'plugin_enable';
          await deps.store.setEnabled(id, hash, enable);
          sharedRuntimeObservability.recordEvent('plugin', id, enable ? 'enabled' : 'disabled', null);
        }
        return text({ status: 'succeeded', id, hash, operation: name });
      }) }));
  }
  for (const name of ['plugin_rollback', 'plugin_restore', 'plugin_export']) {
    tools.push(makeAgentTool({ name, description: 'Apply ' + name + ' to the installed plugin id (expected_hash required).',
      needsApproval: true, allowsAutoApproval: false, parameters: () => makeInputSchemaObj({ id: stringProperty, expected_hash: stringProperty }, ['id', 'expected_hash']),
      execute: guarded(async (input) => {
        const id = stringInput(input, 'id'), hash = stringInput(input, 'expected_hash');
        if (name === 'plugin_rollback') return text(JSON.parse(JSON.stringify(await deps.store.rollback(id, hash))) as JsonObject);
        if (name === 'plugin_export') {
          const bytes = await deps.store.exportArchive(id, hash);
          const archive = JSON.parse(pluginFileText({ path: id + '.amberplugin', data: Array.from(bytes) })) as JsonValue;
          return text({ filename: id + '.amberplugin', archive });
        }
        await deps.store.restore(id, hash);
        return text({ status: 'succeeded', id, hash, operation: name });
      }) }));
  }
  for (const entry of deps.installed) {
    if (!entry.enabled || entry.package === null) continue;
    for (const raw of entry.package.tools) {
      const descriptor = JSON.parse(JSON.stringify(raw)) as PluginDescriptor;
      tools.push(makeAgentTool({ name: descriptor.toolId, description: descriptor.description +
        ' (plugin ' + descriptor.pluginId + ', version ' + descriptor.version + ', hash ' + descriptor.packageHash + '). Each host call uses its current approval.',
        pluginEnvelope: descriptor.envelope, allowsAutoApproval: false,
        parameters: () => ({
          type: 'object', properties: (descriptor.inputSchema['properties'] ?? {}) as JsonObject,
          required: Array.isArray(descriptor.inputSchema['required']) ? descriptor.inputSchema['required'] as string[] : null,
          jsonSchema: descriptor.inputSchema,
        }), execute: adapterRequired }));
    }
  }
  return tools;
};
