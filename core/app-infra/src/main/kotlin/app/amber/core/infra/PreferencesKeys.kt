package app.amber.core.infra

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

/**
 * Single source of truth for Settings DataStore Preferences keys.
 *
 * Migrated from SettingsStore.Companion during M1.1.8e (god class deletion).
 * All keys preserve their original string identifiers — the on-disk DataStore
 * schema is unchanged.
 */
object PreferencesKeys {
    // 版本号
    val VERSION = intPreferencesKey("data_version")

    // UI设置
    val DISPLAY_SETTING = stringPreferencesKey("display_setting")
    val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

    // 模型选择
    val ENABLE_WEB_SEARCH = booleanPreferencesKey("enable_web_search")
    val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
    val SELECT_MODEL = stringPreferencesKey("chat_model")
    val TITLE_MODEL = stringPreferencesKey("title_model")
    val SUGGESTION_MODEL = stringPreferencesKey("suggestion_model")
    val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
    val TITLE_PROMPT = stringPreferencesKey("title_prompt")
    val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
    val OCR_MODEL = stringPreferencesKey("ocr_model")
    val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
    val TASK_MODELS = stringPreferencesKey("task_models")
    val COMPRESS_MODEL = stringPreferencesKey("compress_model")
    val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
    val MODEL_GROUP_SESSION_DEFAULTS = stringPreferencesKey("model_group_session_defaults")

    // 提供商
    val MAGPIE_ROUTES = stringPreferencesKey("magpie_routes")
    val HIDDEN_MODEL_IDS = stringPreferencesKey("hidden_model_ids")
    val PROVIDERS = stringPreferencesKey("providers")

    // Single Amber runtime settings. The legacy AMBER_PROFILE/list keys below are
    // read-only migration inputs; new writes use these direct keys instead.
    val AMBER_SYSTEM_PROMPT = stringPreferencesKey("amber_system_prompt")
    val AMBER_TEMPERATURE = stringPreferencesKey("amber_temperature")
    val AMBER_TOP_P = stringPreferencesKey("amber_top_p")
    val AMBER_CONTEXT_MESSAGE_SIZE = intPreferencesKey("amber_context_message_size")
    val AMBER_STREAM_OUTPUT = booleanPreferencesKey("amber_stream_output")
    val AMBER_MESSAGE_TEMPLATE = stringPreferencesKey("amber_message_template")
    val AMBER_PRESET_MESSAGES = stringPreferencesKey("amber_preset_messages")
    val AMBER_REGEXES = stringPreferencesKey("amber_regexes")
    val AMBER_REASONING_LEVEL = stringPreferencesKey("amber_reasoning_level")
    val AMBER_MAX_TOKENS = intPreferencesKey("amber_max_tokens")
    val AMBER_CUSTOM_HEADERS = stringPreferencesKey("amber_custom_headers")
    val AMBER_CUSTOM_BODIES = stringPreferencesKey("amber_custom_bodies")
    val AMBER_REMEMBERED_REASONING_LEVELS = stringPreferencesKey("amber_remembered_reasoning_levels")
    val AMBER_ENABLED_SKILLS = stringPreferencesKey("amber_enabled_skills")
    val AMBER_ENABLED_MCP_SERVER_IDS = stringPreferencesKey("amber_enabled_mcp_server_ids")
    val AMBER_ENABLED_MODE_INJECTION_IDS = stringPreferencesKey("amber_enabled_mode_injection_ids")
    val AMBER_ENABLED_LOREBOOK_IDS = stringPreferencesKey("amber_enabled_lorebook_ids")

    // Legacy read-only compatibility keys. New writes never recreate these.
    val AMBER_PROFILE = stringPreferencesKey("amber_profile")
    val LEGACY_SELECTED_ASSISTANT = stringPreferencesKey("select_assistant")
    val LEGACY_ASSISTANTS = stringPreferencesKey("assistants")
    val LEGACY_ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

    // 搜索
    val SEARCH_SERVICES = stringPreferencesKey("search_services")
    val SEARCH_COMMON = stringPreferencesKey("search_common")
    val SEARCH_SELECTED = intPreferencesKey("search_selected")
    val SEARCH_ENABLED_SERVICE_IDS = stringPreferencesKey("search_enabled_service_ids")
    val SEARCH_BUILTIN_DUCKDUCKGO_ENABLED = booleanPreferencesKey("search_builtin_duckduckgo_enabled")
    val SEARCH_BUILTIN_BING_ENABLED = booleanPreferencesKey("search_builtin_bing_enabled")
    val SEARCH_BUILTIN_JINA_ENABLED = booleanPreferencesKey("search_builtin_jina_enabled")
    val SEARCH_BUILTIN_WIKIPEDIA_ENABLED = booleanPreferencesKey("search_builtin_wikipedia_enabled")
    val SEARCH_BUILTIN_HACKERNEWS_ENABLED = booleanPreferencesKey("search_builtin_hackernews_enabled")
    val SEARCH_GOOGLE_WEBVIEW_FALLBACK_ENABLED = booleanPreferencesKey("search_google_webview_fallback_enabled")

    // MCP
    val MCP_SERVERS = stringPreferencesKey("mcp_servers")

    // WebDAV
    val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

    // S3
    val S3_CONFIG = stringPreferencesKey("s3_config")

    // -----------------------------------------------------------------------
    // P1-01 SecretStore: reference + 掩码位（真实凭据只存在于 SecretStore，
    // 永不进入 DataStore）。值为 List<SecretReference> 的 JSON。
    // -----------------------------------------------------------------------
    val SECRET_REFS = stringPreferencesKey("secret_refs")

    // 提示词注入
    val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
    val LOREBOOKS = stringPreferencesKey("lorebooks")
    val QUICK_MESSAGES = stringPreferencesKey("quick_messages")
    val AGENT_RUNTIME = stringPreferencesKey("agent_runtime")

    // Jev 判断服务（独立于聊天 provider）
    val JEV = stringPreferencesKey("jev")
    // 备份提醒
    val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

    // 同步与备份
    val SYNC_SETTINGS = stringPreferencesKey("sync_settings")

    // 日志
    val REQUEST_LOGGING_ENABLED = booleanPreferencesKey("request_logging_enabled")

    // 统计
    val LAUNCH_COUNT = intPreferencesKey("launch_count")

    // [Review fix] One-shot flag so the per-load migration that seeds
    // gpt-image-2 / nano-banana-2 into the built-in OpenAI / Gemini
    // providers fires exactly once. Without this gate, a user who
    // intentionally deletes the seeded model gets it resurrected on
    // the next save flow.
    val SEEDED_IMAGE_MODELS_V1 = booleanPreferencesKey("seeded_image_models_v1")

    // Same one-shot pattern for the visual-routing slash commands
    // (/draw / /diagram / /slide). Seeded into settings.quickMessages
    // global pool for the single Amber chat on the first load that sees this
    // version <1.
    val SEEDED_ROUTING_QUICK_MESSAGES_V1 =
        booleanPreferencesKey("seeded_routing_quick_messages_v1")

    // 赞助提醒
    val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

    // -----------------------------------------------------------------------
    // Phase 2 Rust JNI production switches. All default to false so JVM stays
    // the default code path until a user opts in via Settings → Developer or
    // until Remote Config flips a cohort to enabled. See SPIKE_PLAN §8.3.
    // -----------------------------------------------------------------------
    val NATIVE_PATH_OFFICE = booleanPreferencesKey("native_path_office")
    val NATIVE_PATH_HIGHLIGHT = booleanPreferencesKey("native_path_highlight")
    val NATIVE_PATH_REGEX = booleanPreferencesKey("native_path_regex")
    val NATIVE_PATH_MARKDOWN_HTML = booleanPreferencesKey("native_path_markdown_html")
    val NATIVE_PATH_MARKDOWN_AST = booleanPreferencesKey("native_path_markdown_ast")
    /** TA5.9 sync-crypto: PBKDF2-HMAC-SHA256 + AES-256-GCM + SHA-256 + HMAC for backup/restore. */
    val NATIVE_PATH_SYNC_CRYPTO = booleanPreferencesKey("native_path_sync_crypto")
    /** Fraction of native calls that also run JVM for diff comparison. 0.0..1.0. */
    val NATIVE_PATH_SAMPLING_RATE = floatPreferencesKey("native_path_sampling_rate")

    // -----------------------------------------------------------------------
    // Capability parity plan (docs/plans/2026-08-13-android-ios-capability-
    // parity-closure-plan.md, Phase 0). One independent switch per capability;
    // all default OFF. Release turns each on per milestone. Disabling a switch
    // must never delete or rewrite user data — only the boolean key is touched.
    // -----------------------------------------------------------------------
    fun capabilityFlag(id: String): Preferences.Key<Boolean> =
        booleanPreferencesKey("capability_$id")

    // -----------------------------------------------------------------------
    // P2-01 capability permissions (parity plan §8 P2-01). JSON values:
    //  - capability_policies: {"filesystem.write":"auto", ...} — per-capability
    //    disabled/ask/auto policy; a missing entry means "no override".
    //  - capability_policy_overrides: sparse assistant/workspace/conversation
    //    overrides; missing values inherit from the less-specific scope.
    //  - approval_history: recent approval audit entries (digests only, no
    //    plaintext args), capped at APPROVAL_HISTORY_MAX_ENTRIES.
    // -----------------------------------------------------------------------
    val CAPABILITY_POLICIES = stringPreferencesKey("capability_policies")
    val CAPABILITY_POLICY_OVERRIDES = stringPreferencesKey("capability_policy_overrides")
    val APPROVAL_HISTORY = stringPreferencesKey("approval_history")

    // -----------------------------------------------------------------------
    // P4-01 declarative recipes (parity plan §10 P4-01): JSON value of the
    // installed recipe registry (manifests + one previous version). Recipes
    // are declarative tool orchestrations and never carry code or secrets.
    // -----------------------------------------------------------------------
    val RECIPE_REGISTRY = stringPreferencesKey("recipe_registry")

    // -----------------------------------------------------------------------
    // P4-03 persistent JS cells (parity plan §10 P4-03): JSON list of cell
    // records — metadata + store content + terminal state only, never an
    // in-flight JS stack. Disabling the js_cell_runtime flag keeps the data
    // (rollback rules §17.2).
    // -----------------------------------------------------------------------
    val JS_CELLS = stringPreferencesKey("js_cells")
}
