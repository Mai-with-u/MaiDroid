// MaiDroid 远程运维 Cloudflare Worker 入口：
// 1. GET  /v1/manifest.json — 下发 ECDSA 签名的远程公告与动态排障热规则（带边缘缓存与 ETag）
// 2. POST /v1/diag          — 已下线（对 <= 0.4.2 老客户端返回 410 提示改用导出诊断包或升级）
// 3. POST /v1/telemetry     — 接收无感匿名枚举心跳
// 4. POST /v1/error-report  — 接收脱敏后的崩溃堆栈与安装/启动报错并按指纹聚合
// 5. GET  /admin & /admin/api/* — 单页管理后台

import { buildConsoleBundle } from "./adminConsole.ts";
import { ADMIN_HTML, ADMIN_PAGE_HEADERS } from "./adminHtml.ts";
import {
  handleAccountRoute,
  handleLogin,
  hasRole,
  meOf,
  requiredRoleFor,
  resolvePrincipal,
  ROLE_LABEL,
  writeAudit,
} from "./adminAuth.ts";
import { buildAdminOverview } from "./adminOverview.ts";
import {
  sha256Hex,
  signManifestPayload,
} from "./crypto.ts";
import {
  compareAppVersion,
  MAX_ERROR_REPORT_BYTES,
  MAX_SAMPLES_PER_ISSUE,
  normalizeIssueStatus,
  redactRuntimeText,
  safeContext,
  resolveNextIssueStatus,
  shouldStoreSample,
  summarizeSampleDistribution,
  validateErrorReportPayload,
} from "./errorAggregation.ts";
import {
  DEVICE_PRESENCE_TTL_SECONDS,
  type ExistingPresenceRow,
  mergePresenceState,
  ONLINE_WINDOW_SECONDS,
  parsePowerTelemetry,
} from "./telemetryPresence.ts";

export interface Env {
  DB: D1Database;
  SIGNING_KEY_ID?: string;
  SIGNING_PRIVATE_KEY?: string;
  ADMIN_TOKEN?: string;
  IP_HASH_SALT?: string;
}

const MAX_TELEMETRY_BYTES = 4 * 1024;
const TELEMETRY_TTL_SECONDS = 30 * 86400;

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const { pathname } = url;

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    try {
      if (pathname === "/v1/manifest.json" && request.method === "GET") {
        return await handleGetManifest(request, env, ctx);
      }
      if (pathname === "/v1/diag" && request.method === "POST") {
        return jsonResponse(
          { error: "故障求助码功能已下线，请升级至最新版 MaiDroid 或改用「导出诊断包」提交至 QQ 反馈群 / GitHub Issue。" },
          410
        );
      }
      if (pathname === "/v1/telemetry" && request.method === "POST") {
        return await handleTelemetry(request, env, ctx);
      }
      if (pathname === "/v1/error-report" && request.method === "POST") {
        return await handleErrorReport(request, env, ctx);
      }
      if (pathname === "/admin" && request.method === "GET") {
        // 只下发登录闸门，控制台标记与脚本要等口令校验通过后经 /admin/api/console 获取
        return new Response(ADMIN_HTML, { headers: ADMIN_PAGE_HEADERS });
      }
      if (pathname.startsWith("/admin/api/")) {
        // 管理接口一律禁止任何缓存，避免共享代理或浏览器把遥测与报错现场落盘
        const adminResp = await handleAdminApi(request, env, url);
        adminResp.headers.set("Cache-Control", "no-store");
        return adminResp;
      }
      return jsonResponse({ error: "Not found" }, 404);
    } catch (err) {
      const msg = err instanceof Error ? err.message : "Internal error";
      return jsonResponse({ error: msg }, 500);
    }
  },
};

async function handleGetManifest(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
  const cache = caches.default;
  const cacheKey = new Request(new URL("/v1/manifest.json", request.url).toString(), { method: "GET" });
  const cached = await cache.match(cacheKey);

  if (cached) {
    const etag = cached.headers.get("ETag");
    if (etag && request.headers.get("If-None-Match") === etag) {
      return new Response(null, { status: 304, headers: { ETag: etag, ...corsHeaders() } });
    }
    return cached;
  }

  const row = await env.DB.prepare(
    "SELECT signed_envelope_json, etag FROM manifest_config WHERE id = 1"
  ).first<{ signed_envelope_json: string; etag: string }>();

  let bodyJson: string;
  let etag: string;
  if (row) {
    bodyJson = row.signed_envelope_json;
    etag = row.etag;
  } else {
    if (!env.SIGNING_PRIVATE_KEY) {
      return jsonResponse({ error: "SIGNING_PRIVATE_KEY not configured" }, 503);
    }
    const now = Math.floor(Date.now() / 1000);
    const emptyPayload = JSON.stringify({ version: 0, generatedAt: now, announcements: [], failureHints: [] });
    const signed = await signManifestPayload(emptyPayload, env.SIGNING_PRIVATE_KEY, env.SIGNING_KEY_ID || "2026-k1");
    bodyJson = JSON.stringify(signed);
    etag = `"${(await sha256Hex(bodyJson)).slice(0, 16)}"`;
  }

  if (request.headers.get("If-None-Match") === etag) {
    return new Response(null, { status: 304, headers: { ETag: etag, ...corsHeaders() } });
  }

  const response = new Response(bodyJson, {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "public, max-age=60, s-maxage=300",
      ETag: etag,
      ...corsHeaders(),
    },
  });
  ctx.waitUntil(cache.put(cacheKey, response.clone()));
  return response;
}

async function handleTelemetry(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
  const rawText = await request.text();
  if (rawText.length > MAX_TELEMETRY_BYTES) {
    return jsonResponse({ error: "Payload too large" }, 413);
  }
  if (!(await checkRateLimit(request, env, "tel", 120, 3600))) {
    return jsonResponse({ error: "Rate limited" }, 429);
  }

  const body = JSON.parse(rawText) as Record<string, unknown>;
  const installId = safeStr(body.installId, 64);
  const eventType = safeStr(body.event, 32);
  const appVersion = safeStr(body.appVersion, 32);
  if (!installId || !eventType || !appVersion) {
    return jsonResponse({ error: "Missing required fields" }, 400);
  }

  const now = Math.floor(Date.now() / 1000);
  const manufacturer = safeStr(body.manufacturer, 48) || "unknown";
  const model = safeStr(body.model, 64) || "unknown";
  const sdkInt = typeof body.sdkInt === "number" ? Math.trunc(body.sdkInt) : 0;
  const versionCode = typeof body.versionCode === "number" && Number.isInteger(body.versionCode) ? body.versionCode : 0;
  const buildType = (safeStr(body.buildType, 16) || "release").toLowerCase();
  // 独立的自愈计数只统计正式版，测试包不向正式看板注入恢复事件。
  if (buildType !== "release" && /^recovery_(ssh|apt|git|appcheck)$/.test(eventType)) {
    return jsonResponse({ ok: true });
  }
  const oobeStep = safeStr(body.oobeStep, 24);
  const setupComplete = body.setupComplete === true;
  const activeQqClient = safeStr(body.activeQqClient, 24);
  const errorCode = safeStr(body.errorCode, 48);
  const lastExitReason = safeStr(body.lastExitReason, 80);
  const power = parsePowerTelemetry(body.power);

  const prev = await env.DB.prepare("SELECT * FROM device_presence WHERE install_id = ?")
    .bind(installId)
    .first<ExistingPresenceRow>();
  const merged = mergePresenceState(
    prev ?? null,
    {
      installId,
      eventType,
      appVersion,
      versionCode,
      buildType,
      manufacturer,
      model,
      sdkInt,
      oobeStep,
      setupComplete,
      activeQqClient,
      lastExitReason,
      power,
    },
    now
  );
  const r = merged.row;

  await env.DB.prepare(
    `INSERT INTO device_presence (
       install_id, first_seen_at, last_seen_at, last_online_at, is_online, last_hourly_event_at,
       app_version, version_code, build_type, manufacturer, model, sdk_int,
       oobe_step, setup_complete, active_qq_client, last_exit_reason,
       battery_pct, battery_temp_c, peak_temp_c, peak_temp_at, battery_voltage_mv,
       battery_charging, charge_plug, battery_current_ma,
       discharge_rate_pct_hr, discharge_rate_at, charge_rate_pct_hr, charge_rate_at,
       charging_drain, last_charging_drain_at, thermal_status, app_cpu_pct,
       screen_on, screen_on_pct, keep_screen_on, cpu_affinity_pinned, desktop_pet_running,
       power_updated_at
     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT(install_id) DO UPDATE SET
       last_seen_at = excluded.last_seen_at,
       last_online_at = excluded.last_online_at,
       is_online = excluded.is_online,
       last_hourly_event_at = excluded.last_hourly_event_at,
       app_version = excluded.app_version,
       version_code = excluded.version_code,
       build_type = excluded.build_type,
       manufacturer = excluded.manufacturer,
       model = excluded.model,
       sdk_int = excluded.sdk_int,
       oobe_step = excluded.oobe_step,
       setup_complete = excluded.setup_complete,
       active_qq_client = excluded.active_qq_client,
       last_exit_reason = excluded.last_exit_reason,
       battery_pct = excluded.battery_pct,
       battery_temp_c = excluded.battery_temp_c,
       peak_temp_c = excluded.peak_temp_c,
       peak_temp_at = excluded.peak_temp_at,
       battery_voltage_mv = excluded.battery_voltage_mv,
       battery_charging = excluded.battery_charging,
       charge_plug = excluded.charge_plug,
       battery_current_ma = excluded.battery_current_ma,
       discharge_rate_pct_hr = excluded.discharge_rate_pct_hr,
       discharge_rate_at = excluded.discharge_rate_at,
       charge_rate_pct_hr = excluded.charge_rate_pct_hr,
       charge_rate_at = excluded.charge_rate_at,
       charging_drain = excluded.charging_drain,
       last_charging_drain_at = excluded.last_charging_drain_at,
       thermal_status = excluded.thermal_status,
       app_cpu_pct = excluded.app_cpu_pct,
       screen_on = excluded.screen_on,
       screen_on_pct = excluded.screen_on_pct,
       keep_screen_on = excluded.keep_screen_on,
       cpu_affinity_pinned = excluded.cpu_affinity_pinned,
       desktop_pet_running = excluded.desktop_pet_running,
       power_updated_at = excluded.power_updated_at`
  )
    .bind(
      r.install_id,
      r.first_seen_at,
      r.last_seen_at,
      r.last_online_at,
      r.is_online,
      r.last_hourly_event_at,
      r.app_version,
      r.version_code,
      r.build_type,
      r.manufacturer,
      r.model,
      r.sdk_int,
      r.oobe_step,
      r.setup_complete,
      r.active_qq_client,
      r.last_exit_reason,
      r.battery_pct,
      r.battery_temp_c,
      r.peak_temp_c,
      r.peak_temp_at,
      r.battery_voltage_mv,
      r.battery_charging,
      r.charge_plug,
      r.battery_current_ma,
      r.discharge_rate_pct_hr,
      r.discharge_rate_at,
      r.charge_rate_pct_hr,
      r.charge_rate_at,
      r.charging_drain,
      r.last_charging_drain_at,
      r.thermal_status,
      r.app_cpu_pct,
      r.screen_on,
      r.screen_on_pct,
      r.keep_screen_on,
      r.cpu_affinity_pinned,
      r.desktop_pet_running,
      r.power_updated_at
    )
    .run();

  if (merged.shouldInsertTelemetryEvent) {
    await env.DB.prepare(
      `INSERT INTO telemetry_events
       (created_at, install_id, event_type, app_version, manufacturer, model, sdk_int,
        oobe_step, setup_complete, active_qq_client, error_code, last_exit_reason)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
      .bind(
        now,
        installId,
        eventType,
        appVersion,
        manufacturer,
        model,
        sdkInt,
        oobeStep,
        setupComplete ? 1 : 0,
        activeQqClient,
        errorCode,
        lastExitReason
      )
      .run();
  }

  if (Math.random() < 0.05) {
    ctx.waitUntil(
      Promise.all([
        env.DB.prepare("DELETE FROM telemetry_events WHERE created_at < ?")
          .bind(now - TELEMETRY_TTL_SECONDS)
          .run(),
        env.DB.prepare("DELETE FROM device_presence WHERE last_seen_at < ?")
          .bind(now - DEVICE_PRESENCE_TTL_SECONDS)
          .run(),
      ])
    );
  }
  return jsonResponse({ ok: true }, 200);
}

// 接收客户端自动上报的脱敏异常现场：校验并按“指纹 + buildType”合并问题、统计受影响设备数并抽样保留代表性现场
async function handleErrorReport(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
  if (!(await checkRateLimit(request, env, "err", 20, 3600))) {
    return jsonResponse({ error: "Rate limited" }, 429);
  }

  const rawBytes = new Uint8Array(await request.arrayBuffer());
  if (rawBytes.length === 0) {
    return jsonResponse({ error: "Empty payload" }, 400);
  }

  let bodyText: string;
  if (rawBytes.length >= 2 && rawBytes[0] === 0x1f && rawBytes[1] === 0x8b) {
    if (rawBytes.length > MAX_ERROR_REPORT_BYTES) {
      return jsonResponse({ error: "Payload too large" }, 413);
    }
    bodyText = await gunzipLimitedText(rawBytes, 32 * 1024);
  } else {
    if (rawBytes.length > MAX_ERROR_REPORT_BYTES) {
      return jsonResponse({ error: "Payload too large" }, 413);
    }
    bodyText = new TextDecoder("utf-8", { fatal: true }).decode(rawBytes);
  }

  let parsedRaw: unknown;
  try {
    parsedRaw = JSON.parse(bodyText);
  } catch {
    return jsonResponse({ error: "Invalid JSON" }, 400);
  }

  const report = validateErrorReportPayload(parsedRaw);
  if (!report) {
    return jsonResponse({ error: "Invalid error report fields" }, 400);
  }

  const now = Math.floor(Date.now() / 1000);
  const existingIssue = await env.DB.prepare(
    "SELECT status, last_version FROM error_issues WHERE fingerprint = ? AND build_type = ?"
  )
    .bind(report.fingerprint, report.buildType)
    .first<{ status: string; last_version: string }>();

  const installInsert = await env.DB.prepare(
    `INSERT OR IGNORE INTO error_issue_installs (fingerprint, build_type, install_id, last_seen_at)
     VALUES (?, ?, ?, ?)`
  )
    .bind(report.fingerprint, report.buildType, report.installId, now)
    .run();
  const isNewInstall = (installInsert.meta?.changes ?? 0) > 0;
  if (!isNewInstall) {
    await env.DB.prepare(
      "UPDATE error_issue_installs SET last_seen_at = ? WHERE fingerprint = ? AND build_type = ? AND install_id = ?"
    )
      .bind(now, report.fingerprint, report.buildType, report.installId)
      .run();
  }

  if (!existingIssue) {
    await env.DB.prepare(
      `INSERT INTO error_issues
       (fingerprint, build_type, category, error_code, title, status,
        first_seen_at, last_seen_at, first_version, last_version, total_count, affected_installs)
       VALUES (?, ?, ?, ?, ?, 'open', ?, ?, ?, ?, 1, 1)`
    )
      .bind(
        report.fingerprint,
        report.buildType,
        report.category,
        report.errorCode,
        report.title,
        now,
        now,
        report.appVersion,
        report.appVersion
      )
      .run();
  } else {
    const nextStatus = resolveNextIssueStatus(
      existingIssue.status,
      existingIssue.last_version,
      report.appVersion
    );
    const nextLastVersion =
      compareAppVersion(report.appVersion, existingIssue.last_version) >= 0
        ? report.appVersion
        : existingIssue.last_version;
    await env.DB.prepare(
      `UPDATE error_issues
       SET last_seen_at = ?, last_version = ?, title = ?, error_code = ?, status = ?,
           total_count = total_count + 1, affected_installs = affected_installs + ?
       WHERE fingerprint = ? AND build_type = ?`
    )
      .bind(
        now,
        nextLastVersion,
        report.title,
        report.errorCode,
        nextStatus,
        isNewInstall ? 1 : 0,
        report.fingerprint,
        report.buildType
      )
      .run();
  }

  const existingSamples = await env.DB.prepare(
    `SELECT app_version, manufacturer FROM error_samples
     WHERE fingerprint = ? AND build_type = ?
     ORDER BY created_at DESC, id DESC LIMIT ?`
  )
    .bind(report.fingerprint, report.buildType, MAX_SAMPLES_PER_ISSUE)
    .all<{ app_version: string; manufacturer: string }>();

  if (shouldStoreSample(existingSamples.results ?? [], report, MAX_SAMPLES_PER_ISSUE)) {
    await env.DB.prepare(
      `INSERT INTO error_samples
       (fingerprint, build_type, created_at, app_version, version_code,
        manufacturer, model, sdk_int, error_code, message, context_text, extra_json)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
    )
      .bind(
        report.fingerprint,
        report.buildType,
        now,
        report.appVersion,
        report.versionCode,
        report.manufacturer,
        report.model,
        report.sdkInt,
        report.errorCode,
        report.message,
        report.contextText,
        JSON.stringify(report.extra)
      )
      .run();

    await env.DB.prepare(
      `DELETE FROM error_samples
       WHERE fingerprint = ? AND build_type = ?
         AND id NOT IN (
           SELECT id FROM error_samples
           WHERE fingerprint = ? AND build_type = ?
           ORDER BY created_at DESC, id DESC LIMIT ?
         )`
    )
      .bind(
        report.fingerprint,
        report.buildType,
        report.fingerprint,
        report.buildType,
        MAX_SAMPLES_PER_ISSUE
      )
      .run();
  }

  if (Math.random() < 0.05) {
    ctx.waitUntil(
      env.DB.prepare("DELETE FROM error_issue_installs WHERE last_seen_at < ?")
        .bind(now - TELEMETRY_TTL_SECONDS)
        .run()
    );
  }
  return jsonResponse({ ok: true, fingerprint: report.fingerprint }, 200);
}

async function handleAdminApi(request: Request, env: Env, url: URL): Promise<Response> {
  const sub = url.pathname.slice("/admin/api/".length);
  // 登录：账号 + 口令（账号留空则用 ADMIN_TOKEN），成功后换发 12 小时会话令牌
  if (sub === "login" && request.method === "POST") {
    return await handleLogin(request, env);
  }

  // 认人：会话令牌或直接携带 ADMIN_TOKEN；认不出来按 IP 计失败次数
  const principal = await resolvePrincipal(request, env);
  if (!principal) {
    if (!(await checkRateLimit(request, env, "admin_fail", 8, 900))) {
      return jsonResponse({ error: "鉴权失败次数过多，请 15 分钟后再试" }, 429);
    }
    return jsonResponse({ error: "未登录或会话已过期" }, 401);
  }
  // 还在用一次性初始口令的成员，除了改口令和退出什么都不能做
  if (principal.mustChange && !["console", "me", "password", "logout"].includes(sub)) {
    return jsonResponse({ error: "请先修改初始口令", code: "must_change" }, 403);
  }
  // 认权：按接口要求的最低角色放行，前端隐藏按钮只是体验，真正的闸门在这里
  const need = requiredRoleFor(sub, request.method);
  if (!hasRole(principal, need)) {
    return jsonResponse({ error: `权限不足：需要「${ROLE_LABEL[need]}」及以上角色` }, 403);
  }

  // 登录闸门校验通过后才拿到控制台本体（标记 + 脚本），同时告知前端当前身份与角色
  if (sub === "console" && request.method === "GET") {
    const bundle = buildConsoleBundle({ maintainer: hasRole(principal, "maintainer"), owner: hasRole(principal, "owner") });
    return jsonResponse({ ...bundle, me: meOf(principal) });
  }
  const accountResp = await handleAccountRoute(sub, request, env, principal);
  if (accountResp) return accountResp;

  if (sub === "manifest" && request.method === "GET") {
    const row = await env.DB.prepare("SELECT version, payload_json FROM manifest_config WHERE id = 1").first<{
      version: number;
      payload_json: string;
    }>();
    return jsonResponse({
      version: row?.version ?? 0,
      payload: row ? JSON.parse(row.payload_json) : { announcements: [], failureHints: [] },
    });
  }

  if (sub === "manifest" && request.method === "PUT") {
    if (!env.SIGNING_PRIVATE_KEY) return jsonResponse({ error: "SIGNING_PRIVATE_KEY 未配置" }, 503);
    const incoming = (await request.json()) as { announcements?: unknown[]; failureHints?: unknown[] };
    const prev = await env.DB.prepare("SELECT version FROM manifest_config WHERE id = 1").first<{ version: number }>();
    const nextVersion = (prev?.version ?? 0) + 1;
    const now = Math.floor(Date.now() / 1000);
    const payloadObj = {
      version: nextVersion,
      generatedAt: now,
      announcements: Array.isArray(incoming.announcements) ? incoming.announcements : [],
      failureHints: Array.isArray(incoming.failureHints) ? incoming.failureHints : [],
    };
    const payloadJson = JSON.stringify(payloadObj);
    const signed = await signManifestPayload(payloadJson, env.SIGNING_PRIVATE_KEY, env.SIGNING_KEY_ID || "2026-k1");
    const envelopeJson = JSON.stringify(signed);
    const etag = `"v${nextVersion}-${(await sha256Hex(envelopeJson)).slice(0, 12)}"`;

    await env.DB.prepare(
      `INSERT INTO manifest_config (id, version, payload_json, signed_envelope_json, etag, updated_at)
       VALUES (1, ?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET
         version = excluded.version,
         payload_json = excluded.payload_json,
         signed_envelope_json = excluded.signed_envelope_json,
         etag = excluded.etag,
         updated_at = excluded.updated_at`
    )
      .bind(nextVersion, payloadJson, envelopeJson, etag, now)
      .run();

    await caches.default.delete(new Request(new URL("/v1/manifest.json", url.origin).toString(), { method: "GET" }));
    await writeAudit(env.DB, principal, "manifest_publish", `v${nextVersion}`, {
      announcements: payloadObj.announcements.length,
      failureHints: payloadObj.failureHints.length,
    });
    return jsonResponse({ version: nextVersion, etag, payload: payloadObj });
  }

  // 控制台“01 总览”大屏一次拉齐：KPI、30 日健康条带、7×24 热力、分布与组件状态
  if (sub === "overview" && request.method === "GET") {
    return jsonResponse(await buildAdminOverview(env.DB, Math.floor(Date.now() / 1000)));
  }

  if (sub === "stats" && request.method === "GET") {
    const now = Math.floor(Date.now() / 1000);
    const since = now - 7 * 86400;
    const sinceOnline = now - ONLINE_WINDOW_SECONDS;
    const [onlineRow, totals, openReleaseIssues, topErrors, topExits] = await Promise.all([
      env.DB.prepare(
        "SELECT COUNT(*) AS cnt FROM device_presence WHERE is_online = 1 AND last_online_at >= ?"
      ).bind(sinceOnline).first<{ cnt: number }>(),
      env.DB.prepare(
        `SELECT COUNT(*) AS uniq,
                COALESCE(SUM(CASE WHEN setup_complete = 1 THEN 1 ELSE 0 END), 0) AS done
         FROM device_presence WHERE last_seen_at >= ?`
      ).bind(since).first<{ uniq: number; done: number }>(),
      env.DB.prepare(
        "SELECT COUNT(*) AS cnt FROM error_issues WHERE build_type = 'release' AND status = 'open'"
      ).first<{ cnt: number }>(),
      env.DB.prepare(
        `SELECT error_code AS label, COUNT(*) AS count FROM telemetry_events
         WHERE created_at >= ? AND error_code IS NOT NULL AND error_code != ''
         GROUP BY error_code ORDER BY count DESC LIMIT 8`
      ).bind(since).all<{ label: string; count: number }>(),
      env.DB.prepare(
        `SELECT last_exit_reason AS label, COUNT(*) AS count FROM telemetry_events
         WHERE created_at >= ? AND last_exit_reason IS NOT NULL AND last_exit_reason != ''
         GROUP BY last_exit_reason ORDER BY count DESC LIMIT 8`
      ).bind(since).all<{ label: string; count: number }>(),
    ]);
    return jsonResponse({
      onlineNow: onlineRow?.cnt ?? 0,
      uniqueInstalls: totals?.uniq ?? 0,
      completedInstalls: totals?.done ?? 0,
      openReleaseIssues: openReleaseIssues?.cnt ?? 0,
      topErrors: topErrors.results ?? [],
      topExitReasons: topExits.results ?? [],
    });
  }

  // 管理台查询自动报错聚合列表，默认仅看 release，按影响设备数与频次倒序排列
  if (sub === "errors" && request.method === "GET") {
    const includeDebug = url.searchParams.get("includeDebug") === "1";
    const statusParam = (url.searchParams.get("status") || "open").trim().toLowerCase();
    const categoryParam = (url.searchParams.get("category") || "all").trim().toLowerCase();

    const conditions: string[] = [];
    const bindings: Array<string | number> = [];
    if (!includeDebug) {
      conditions.push("build_type = 'release'");
    }
    if (statusParam === "open" || statusParam === "resolved" || statusParam === "ignored") {
      conditions.push("status = ?");
      bindings.push(statusParam);
    }
    if (categoryParam === "crash" || categoryParam === "install" || categoryParam === "maibot_boot") {
      conditions.push("category = ?");
      bindings.push(categoryParam);
    }

    const whereSql = conditions.length > 0 ? `WHERE ${conditions.join(" AND ")}` : "";
    const [listRes, summaryRes, healed] = await Promise.all([
      env.DB.prepare(
        `SELECT fingerprint, build_type, category, error_code, title, status,
                first_seen_at, last_seen_at, first_version, last_version,
                total_count, affected_installs,
                (SELECT message FROM error_samples s WHERE s.build_type = error_issues.build_type
                    AND s.fingerprint = error_issues.fingerprint ORDER BY s.created_at DESC, s.id DESC LIMIT 1) AS last_message
         FROM error_issues
         ${whereSql}
         ORDER BY affected_installs DESC, total_count DESC, last_seen_at DESC
         LIMIT 50`
      )
        .bind(...bindings)
        .all(),
      env.DB.prepare(
        `SELECT build_type, status, COUNT(*) AS cnt FROM error_issues GROUP BY build_type, status`
      ).all<{ build_type: string; status: string; cnt: number }>(),
      env.DB.prepare(
        `SELECT event_type, COUNT(*) AS n FROM telemetry_events
          WHERE created_at >= unixepoch()-604800 AND event_type IN
            ('recovery_ssh','recovery_apt','recovery_appcheck','recovery_git')
          GROUP BY event_type`
      ).all<{ event_type: string; n: number }>(),
    ]);

    let openCount = 0;
    let resolvedCount = 0;
    let ignoredCount = 0;
    let debugCount = 0;
    for (const row of summaryRes.results ?? []) {
      if (row.build_type === "release") {
        if (row.status === "open") openCount += row.cnt;
        else if (row.status === "resolved") resolvedCount += row.cnt;
        else if (row.status === "ignored") ignoredCount += row.cnt;
      } else {
        debugCount += row.cnt;
      }
    }

    return jsonResponse({
      issues: (listRes.results ?? []).map(row => {
        const { last_message, ...issue } = row;
        return issueForDisplay(issue, last_message);
      }),
      healed: Object.fromEntries((healed.results ?? []).map(row => [row.event_type, row.n])),
      summary: { openCount, resolvedCount, ignoredCount, debugCount },
    });
  }

  // 一键清空测试包（debug）报错数据，严格不影响正式版 release 记录
  if (sub === "errors/debug" && request.method === "DELETE") {
    const [delSamples, delInstalls, delIssues] = await Promise.all([
      env.DB.prepare("DELETE FROM error_samples WHERE build_type = 'debug'").run(),
      env.DB.prepare("DELETE FROM error_issue_installs WHERE build_type = 'debug'").run(),
      env.DB.prepare("DELETE FROM error_issues WHERE build_type = 'debug'").run(),
    ]);
    await writeAudit(env.DB, principal, "debug_clear", null, {
      issues: delIssues.meta?.changes ?? 0,
      samples: delSamples.meta?.changes ?? 0,
    });
    return jsonResponse({
      ok: true,
      deletedIssues: delIssues.meta?.changes ?? 0,
      deletedInstalls: delInstalls.meta?.changes ?? 0,
      deletedSamples: delSamples.meta?.changes ?? 0,
    });
  }

  if (sub.startsWith("errors/") && (request.method === "GET" || request.method === "PATCH")) {
    const rest = sub.slice("errors/".length);
    const parts = rest.split("/");
    if (parts.length !== 2) {
      return jsonResponse({ error: "错误问题路径格式无效" }, 400);
    }
    const buildType = decodeURIComponent(parts[0]).trim().toLowerCase();
    const fingerprint = decodeURIComponent(parts[1]).trim().toLowerCase();
    if (!/^[a-z0-9_-]{1,16}$/.test(buildType) || !/^[a-f0-9]{16,64}$/.test(fingerprint)) {
      return jsonResponse({ error: "构建类型或指纹参数非法" }, 400);
    }

    if (request.method === "GET") {
      const [issue, samplesRes, recovery] = await Promise.all([
        env.DB.prepare(
          `SELECT fingerprint, build_type, category, error_code, title, status,
                  first_seen_at, last_seen_at, first_version, last_version,
                  total_count, affected_installs
           FROM error_issues WHERE fingerprint = ? AND build_type = ?`
        )
          .bind(fingerprint, buildType)
          .first<Record<string, unknown>>(),
        env.DB.prepare(
          `SELECT id, created_at, app_version, version_code, manufacturer, model,
                  sdk_int, error_code, message, context_text, extra_json
           FROM error_samples WHERE fingerprint = ? AND build_type = ?
           ORDER BY created_at DESC, id DESC LIMIT ?`
        )
          .bind(fingerprint, buildType, MAX_SAMPLES_PER_ISSUE)
          .all<{
            id: number;
            created_at: number;
            app_version: string;
            version_code: number;
            manufacturer: string;
            model: string;
            sdk_int: number;
            error_code: string;
            message: string;
            context_text: string;
            extra_json: string;
          }>(),
        // 按同一安装在最近一次报错之后的首个明确事件计数。普通心跳不能证明修复。
        buildType === "release" ? env.DB.prepare(
          `WITH outcomes AS (
             SELECT i.install_id, t.event_type,
                    ROW_NUMBER() OVER (PARTITION BY i.install_id ORDER BY
                      CASE WHEN t.event_type = 'oobe_step' THEN 1 ELSE 0 END, t.created_at, t.id) AS rn
             FROM error_issue_installs i
             LEFT JOIN telemetry_events t ON t.install_id=i.install_id AND t.created_at>i.last_seen_at
               AND (t.event_type IN ('recovery_auto','recovery_manual','recovery_restore',
                    'recovery_repair','recovery_update','recovery_rollback')
                 OR (t.event_type='oobe_step' AND t.setup_complete=1))
             WHERE i.fingerprint=? AND i.build_type=? AND i.last_seen_at>=unixepoch()-2592000
           ) SELECT COALESCE(event_type,'unknown') AS outcome, COUNT(*) AS n
             FROM outcomes WHERE rn=1 GROUP BY 1`
        ).bind(fingerprint, buildType).all<{outcome: string; n: number}>() : null,
      ]);
      if (!issue) {
        return jsonResponse({ error: "未找到该错误问题记录" }, 404);
      }
      const samples = (samplesRes.results ?? []).map(row => {
        let source;
        try { source = JSON.parse(row.extra_json)?.runtime?.source; } catch { source = null; }
        return { ...row, message: redactRuntimeText(row.message),
          context_text: safeContext(String(issue.category), source, row.context_text) };
      });
      return jsonResponse({
        issue: issueForDisplay(issue, samples[0]?.message),
        samples,
        distribution: summarizeSampleDistribution(samples),
        recovery: Object.fromEntries((recovery?.results ?? []).map(row => [row.outcome, row.n])),
      });
    }

    const patchBody = (await request.json().catch(() => ({}))) as { status?: unknown };
    const nextStatus = normalizeIssueStatus(patchBody.status);
    if (!nextStatus) {
      return jsonResponse({ error: "状态值无效，仅支持 open / resolved / ignored" }, 400);
    }
    const updateRes = await env.DB.prepare(
      "UPDATE error_issues SET status = ? WHERE fingerprint = ? AND build_type = ?"
    )
      .bind(nextStatus, fingerprint, buildType)
      .run();
    if ((updateRes.meta?.changes ?? 0) === 0) {
      return jsonResponse({ error: "未找到该错误问题记录" }, 404);
    }
    await writeAudit(env.DB, principal, "error_status", `${buildType}:${fingerprint.slice(0, 16)}`, { status: nextStatus });
    return jsonResponse({ ok: true, status: nextStatus });
  }

  return jsonResponse({ error: "Unknown admin endpoint" }, 404);
}

async function checkRateLimit(
  request: Request,
  env: Env,
  scope: string,
  limit: number,
  windowSeconds: number
): Promise<boolean> {
  const ip = request.headers.get("CF-Connecting-IP") || "local";
  const ipHash = (await sha256Hex(`${env.IP_HASH_SALT || "maidroid-salt"}:${ip}`)).slice(0, 24);
  const now = Math.floor(Date.now() / 1000);
  const key = `${scope}:${ipHash}`;
  const existing = await env.DB.prepare("SELECT count, reset_at FROM rate_limits WHERE bucket_key = ?")
    .bind(key)
    .first<{ count: number; reset_at: number }>();

  if (!existing || existing.reset_at <= now) {
    await env.DB.prepare(
      `INSERT INTO rate_limits (bucket_key, count, reset_at) VALUES (?, 1, ?)
       ON CONFLICT(bucket_key) DO UPDATE SET count = 1, reset_at = excluded.reset_at`
    )
      .bind(key, now + windowSeconds)
      .run();
    return true;
  }
  if (existing.count >= limit) return false;
  await env.DB.prepare("UPDATE rate_limits SET count = count + 1 WHERE bucket_key = ?").bind(key).run();
  return true;
}

async function gunzipLimitedText(gzipBytes: Uint8Array, maxBytes: number): Promise<string> {
  const stream = new Blob([gzipBytes]).stream().pipeThrough(new DecompressionStream("gzip"));
  const reader = stream.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > maxBytes) {
      await reader.cancel();
      throw new Error("Decompressed payload exceeds limit");
    }
    chunks.push(value);
  }
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder("utf-8", { fatal: true }).decode(merged);
}

function safeStr(val: unknown, maxLen: number): string | null {
  if (typeof val !== "string") return null;
  const trimmed = val.trim();
  return trimmed ? trimmed.slice(0, maxLen) : null;
}

function corsHeaders(): Record<string, string> {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET, POST, PUT, PATCH, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization, If-None-Match",
  };
}

function jsonResponse(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", ...corsHeaders() },
  });
}

// 旧标题常来自无关进程。只调整展示，不改历史指纹、状态和统计。
function issueForDisplay(row: Record<string, unknown>, message: unknown) {
  const title = String(row.title ?? "");
  const mixed = /[：:]\s*\[(?:NapCat|SnowLuma|ContainerSSH|MaiBot|麦麦|MaiDroid)/i.test(title);
  const summary = row.category === "install" && mixed
    ? (typeof message === "string" ? message : String(row.error_code)) : title;
  return { ...row, title: redactRuntimeText(summary) };
}
