// NPDev for chat AIs, and the validation service, on Cloudflare. The page is a static file and validates in the visitor's browser. Chat AIs cannot run a
// page, so /mcp and /api/validate validate here, inside one Durable Object: it stays in memory between calls, and the first
// validation of a fresh copy costs about 30 times a later one. No model is stored or logged.
import { DurableObject } from 'cloudflare:workers';
import validator from './npdev-validator.js';
import service from './service.js';
import github from './github.js';
import knowledge from './knowledge.js';
import facts from './facts.json';
import collected from './knowledge.txt'; // JSON, read at the first question: reading it while the Worker starts would slow every start

const MAX_BYTES = 3 * 1024 * 1024;
// A chat AI's calls all come from its company's addresses, so reading is generous; a validation costs far more than a search.
const PER_MINUTE = { heavy: 30, light: 240 };
const CORS = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
  'Access-Control-Allow-Headers': 'Content-Type, Authorization, MCP-Protocol-Version, Mcp-Session-Id, Mcp-Method, Mcp-Name' };
const HTTP_CODES = { invalid_json: 422, not_an_object: 422, bad_request: 422, too_large: 413, rate_limited: 429, not_found: 404, method_not_allowed: 405 };

function json(status, value, headers) {
  return new Response(value === null ? null : JSON.stringify(value),
    { status, headers: { ...CORS, 'Cache-Control': 'no-store', 'Content-Type': 'application/json; charset=utf-8', ...headers } });
}
function refuse(code, message, next, headers) {
  return json(HTTP_CODES[code], service.rejected(code, message, next, Date.now()), headers);
}

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    if (request.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
    if (pathname === '/api/health') return json(200, { status: 'ok' });
    // A connector address is often pasted with a trailing slash.
    if (pathname !== '/mcp' && pathname !== '/mcp/' && pathname !== '/api/validate') {
      return refuse('not_found', 'Unknown address.', 'That address does not exist. Use POST /api/validate with the model.json as the body.');
    }
    if (request.method !== 'POST') {
      return refuse('method_not_allowed', 'Use POST.', 'That method is not allowed here. Use POST /api/validate with the model.json as the body.', { Allow: 'POST' });
    }
    if (Number(request.headers.get('Content-Length')) > MAX_BYTES) {
      return refuse('too_large', 'The model is larger than the 2 MB limit.', 'The model is larger than the 2 MB limit. Send a smaller model.');
    }
    return env.VALIDATOR.get(env.VALIDATOR.idFromName('one')).fetch(request);
  },
};

export class Validator extends DurableObject {
  calls = new Map();
  known = null;

  async fetch(request) {
    const url = new URL(request.url), body = await request.text();
    if (url.pathname === '/api/validate') {
      if (this.tooMany(request, 'heavy')) return refuse('rate_limited', 'Too many calls.', 'Too many calls. Wait a minute and send the same request again.', { 'Retry-After': '60' });
      const answer = service.validate(validator, await github.bodyWithPacks(service, body), Object.fromEntries(url.searchParams));
      return json(answer.status === 'rejected' ? HTTP_CODES[answer.code] : 200, answer);
    }
    let message;
    try { message = JSON.parse(body); } catch { return json(200, { jsonrpc: '2.0', id: null, error: { code: -32700, message: 'Parse error' } }); }
    // The MCP specification: 400 for a version header that is not supported. initialize negotiates in its body.
    const version = request.headers.get('MCP-Protocol-Version');
    if (version && message?.method !== 'initialize' && !facts.protocolVersions.includes(version)) {
      return json(400, { jsonrpc: '2.0', id: message?.id ?? null, error: { code: -32000,
        message: `Bad Request: Unsupported protocol version: ${version.slice(0, 40)} (supported versions: ${facts.protocolVersions.join(', ')})` } });
    }
    if (message?.method === 'tools/call' && this.tooMany(request, knowledge.HEAVY.includes(message.params?.name) ? 'heavy' : 'light')) {
      return json(429, { jsonrpc: '2.0', id: message.id ?? null, error: { code: -32000, message: 'Rate limit exceeded' } }, { 'Retry-After': '60' });
    }
    if (message?.method === 'tools/call' && knowledge.HEAVY.includes(message.params?.name)) {
      const { name, arguments: given } = message.params;
      if (knowledge.SIDES[name]) message.params.arguments = await knowledge.withSidePacks(github, name, given);
      else {
        const whole = await github.withPacks(service, given);
        if (whole !== given) message.params.arguments = { ...given, model: undefined, ...whole };
      }
    }
    const answer = service.mcp(validator, facts, message,
      (name, given) => knowledge.call(name, given, validator, this.known ??= JSON.parse(collected)));
    return answer === null ? json(202, null) : json(200, answer);
  }

  tooMany(request, kind) {
    const who = kind + ' ' + (request.headers.get('CF-Connecting-IP') ?? 'local'), now = Date.now();
    if (this.calls.size > 5000) this.calls.clear();
    const recent = (this.calls.get(who) ?? []).filter((at) => now - at < 60_000);
    if (recent.length < PER_MINUTE[kind]) recent.push(now); else return true;
    this.calls.set(who, recent);
    return false;
  }
}
