// Cloudflare Worker — Mihomo 聚合订阅（新增 TUIC v5 分享链接）
// KV: SUB_DB；环境变量: USERNAME、PASSWORD
// 订阅路径保留原值；建议部署前自行更换，修改 SUB_PATH 即可。
// 内置常见 Mihomo YAML 解析；多UA逐次选优；单文件无依赖。
// 节点内的 YAML 锚点、标签和块字符串暂不支持。
const SUB_PATH = "/sub/aurilin99";
const LOCAL_PATH = "/sub/local";
const LINK_PREFIXES = ["vless://", "vmess://", "trojan://", "ss://", "hysteria2://", "hy2://", "anytls://", "mieru://", "tuic://", "http://", "https://"];

export default {
  async fetch(request, env) {
    try {
      if (!env.SUB_DB || !env.USERNAME || !env.PASSWORD) {
        return plain("请配置 SUB_DB KV 绑定，以及 USERNAME、PASSWORD 环境变量。", 500);
      }
      const url = new URL(request.url);
      const path = url.pathname;
      if (path === SUB_PATH || path === LOCAL_PATH) {
        if (request.method !== "GET") return plain("Method Not Allowed", 405);
        if (path === LOCAL_PATH) await markMobileRefreshRequest(env);
        return await subscription(url, env, path === LOCAL_PATH);
      }
      if (path === "/login") {
        if (request.method === "GET") return page(loginHtml());
        if (request.method !== "POST") return plain("Method Not Allowed", 405);
        const body = await request.json();
        if (body.username !== env.USERNAME || body.password !== env.PASSWORD) {
          return json({ ok: false, message: "用户名或密码错误" }, 401);
        }
        const token = await createSession(env.PASSWORD);
        return json({ ok: true }, 200, {
          "Set-Cookie": "token=" + token + "; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=86400"
        });
      }
      const token = cookieValue(request.headers.get("Cookie") || "", "token");
      if (!(await verifySession(token, env.PASSWORD))) {
        if (path.startsWith("/api/")) return json({ ok: false, message: "请重新登录" }, 401);
        return page(loginHtml());
      }
      if (request.method === "POST") {
        const origin = request.headers.get("Origin");
        if (origin && origin !== url.origin) return json({ ok: false, message: "禁止跨站请求" }, 403);
      }
      if(path==='/mobile' && request.method==='GET')return page(mobileHtml());
      if(path==='/api/mobile/pending' && request.method==='GET'){
        const pending=JSON.parse(await env.SUB_DB.get('mobile:refresh-request:v1')||'null');
        return json({ok:true,pending:!!(pending&&Date.now()-pending.time<90000),requestedAt:pending?.time||null});
      }
      if(path.startsWith('/api/mobile/'))return await mobileAPI(request,env,url);
      if (path === "/api/session" && request.method === "GET") return json({ ok: true });
      if (path === "/" && request.method === "GET") return page(html(url.origin));
      if(path==='/api/settings' && request.method==='GET')return json({ok:true,uaList:await globalUAs(env)});
      if(path==='/api/settings' && request.method==='POST'){
        const body=await request.json();let list;
        try{list=normalizeUAList(body.uaList);}catch(_){return json({ok:false,message:'UA列表无效：最多12个，每个最多1024字符'},400);}
        if(!list.length)return json({ok:false,message:'请至少填写一个UA'},400);
        await env.SUB_DB.put('settings:globalUAList',JSON.stringify(list));
        return json({ok:true,uaList:list,message:'全局UA已保存，所有订阅的节点和流量请求将使用此列表（KV同步可能有延迟）'});
      }
      if (path === "/api/list" && request.method === "GET") return json(await readNodes(env));
      if (path === "/api/add" && request.method === "POST") {
        const body = await request.json();
        const raw = String(body.link || "").trim();
        if (!raw) return json({ ok: false, message: "请输入节点或粘贴配置" }, 400);
        if (raw.length > 2000000) return json({ ok: false, message: "单次内容不能超过200万字符" }, 413);
        const prefix = normalizePrefix(body.prefix);
        const parsed = parsePastedNodes(raw);
        if(parsed.error)return json({ok:false,message:parsed.error},400);
        const candidates = parsed.nodes.map(node => JSON.stringify(node));
        // 原有分享链接 / 远程地址按行添加，独立于新增解析逻辑。
        for (const line of raw.split(/\r?\n/).map(v => v.trim()).filter(Boolean)) {
          if (LINK_PREFIXES.some(prefix => line.startsWith(prefix))) candidates.push(line);
        }
        // 额外兼容直接粘贴 Base64 分享链接订阅。
        if (!candidates.length && !parsed.recognized) candidates.push(...extractLinks(raw));
        const old = await readNodes(env);
        const seen = new Set(old.map(storageKey));
        let added = 0, duplicates = 0;
        for (const candidate of candidates) {
          const value = packEntry(candidate, prefix);
          const key = storageKey(value);
          if (seen.has(key)) { duplicates++; continue; }
          seen.add(key);
          old.push(value);
          added++;
        }
        if (added) await env.SUB_DB.put("nodes", JSON.stringify(old));
        return json({
          ok: added > 0 || duplicates > 0,
          added, duplicates, invalid: parsed.invalid,
          message: "新增 " + added + " 个，重复 " + duplicates + " 个，未识别节点行 " + parsed.invalid + " 行" +
            (!candidates.length ? "。未识别到有效节点。" : "")
        });
      }
      if (path === '/api/source-log' && request.method === 'POST') {
        const body=await request.json();
        const nodes=await readNodes(env);
        if(!Number.isInteger(body.index)||body.index<0||body.index>=nodes.length||nodes[body.index]!==body.value)return json({ok:false,message:'列表已变化，请刷新后重试'},409);
        const stored=nodes[body.index];
        if(!/^https?:\/\//.test(unpackEntry(stored).value))return json({ok:false,message:'只支持远程订阅'},400);
        if(body.refresh===true){
          const defaultUA=await getUpstreamUA(env);
          const result=await fillSourceTraffic(stored,url.origin,env,defaultUA,await inspectSource(stored,url.origin,env,defaultUA));
          await saveSourceLog(env,stored,result.log);
          return json({ok:true,log:result.log});
        }
        const saved=await env.SUB_DB.get(await sourceLogKey(stored));
        return json({ok:true,log:saved?JSON.parse(saved):null});
      }
      if (path === "/api/traffic" && request.method === "POST") {
        const body = await request.json();
        const nodes = await readNodes(env);
        if (!Number.isInteger(body.index) || body.index < 0 || body.index >= nodes.length || nodes[body.index] !== body.value) return json({ok:false,message:"列表已变化，请刷新后重试"},409);
        const entry = unpackEntry(nodes[body.index]);
        if (!/^https?:\/\//.test(entry.value)) return json({ok:false,message:"只有远程订阅可以查询流量"},400);
        const target = new URL(entry.value);
        if (target.origin === url.origin && (target.pathname === SUB_PATH || target.pathname === LOCAL_PATH)) return json({ok:false,message:"不能查询自身聚合订阅"},400);
        if(body.cached===true){const saved=await env.SUB_DB.get(await trafficCacheKey(nodes[body.index]));return json({ok:true,cached:!!saved,...(saved?JSON.parse(saved):{provided:false})});}
        try { return json(await queryTrafficCandidates(nodes[body.index],url.origin,env)); }
        catch(_){return json({ok:false,message:'流量查询失败'},502);}
      }
      if (path === "/api/source-vmess-tls" && request.method === "POST") {
        const body=await request.json();
        const nodes=await readNodes(env);
        if(!Number.isInteger(body.index)||body.index<0||body.index>=nodes.length||nodes[body.index]!==body.value)return json({ok:false,message:"列表已变化，请刷新后重试"},409);
        if(!["inherit","skip","verify"].includes(body.mode))return json({ok:false,message:"证书设置无效"},400);
        const entry=unpackEntry(nodes[body.index]);
        if(!/^https?:\/\//.test(entry.value))return json({ok:false,message:"此设置仅用于远程订阅来源"},400);
        nodes[body.index]=packEntry(entry.value,entry.prefix,sourceUAs(entry)[0],"",body.mode,sourceUAs(entry));
        await env.SUB_DB.put("nodes",JSON.stringify(nodes));
        return json({ok:true,message:"已保存该来源VMess证书设置，请在客户端刷新聚合订阅"});
      }
      if (path === "/api/prefix" && request.method === "POST") {
        const body = await request.json();
        const nodes = await readNodes(env);
        const prefix = normalizePrefix(body.prefix);
        if (!Array.isArray(body.items) || !body.items.length) return json({ ok: false, message: "请选择条目" }, 400);
        const indices = new Set();
        for (const item of body.items) {
          if (!item || !Number.isInteger(item.index) || item.index < 0 || item.index >= nodes.length || nodes[item.index] !== item.value) return json({ ok: false, message: "列表已变化，请刷新后重试" }, 409);
          indices.add(item.index);
        }
        for (const index of indices) { const entry = unpackEntry(nodes[index]); nodes[index] = packEntry(entry.value, prefix, sourceUAs(entry)[0], "", entry.vmessTLS || "inherit", sourceUAs(entry)); }
        await env.SUB_DB.put("nodes", JSON.stringify(nodes));
        return json({ ok: true, message: "已为 " + indices.size + " 个条目" + (prefix ? "设置前缀：" + prefix : "清除前缀") });
      }
      if (path === "/api/delete-batch" && request.method === "POST") {
        const body = await request.json();
        const nodes = await readNodes(env);
        if (!Array.isArray(body.items) || !body.items.length) return json({ ok: false, message: "请选择要删除的条目" }, 400);
        const selected = new Map();
        for (const item of body.items) {
          if (!item || !Number.isInteger(item.index) || item.index < 0 || item.index >= nodes.length || typeof item.value !== "string" || nodes[item.index] !== item.value) {
            return json({ ok: false, message: "列表已变化，请刷新后重新选择；本次未删除任何条目" }, 409);
          }
          selected.set(item.index, item.value);
        }
        const remaining = nodes.filter((_, index) => !selected.has(index));
        await env.SUB_DB.put("nodes", JSON.stringify(remaining));
        return json({ ok: true, deleted: selected.size, message: "已删除 " + selected.size + " 个条目" });
      }
      if (path === "/api/update-source" && request.method === "POST") {
        const body = await request.json();
        const nodes = await readNodes(env);
        const edit = prepareCfSourceEdit(nodes, body, url.origin);
        if (edit.error) return json({ok:false,message:edit.error}, edit.status);
        if (edit.changed) {
          const latest = await readNodes(env);
          if (JSON.stringify(latest) !== JSON.stringify(nodes)) return json({ok:false,message:"列表已变化，本次未保存，请刷新后重试"},409);
          await env.SUB_DB.put("nodes", JSON.stringify(edit.nodes));
        }
        return json({ok:true,stored:edit.stored,index:body.index,prefix:edit.prefix,addressChanged:edit.addressChanged,message:"订阅已原位保存"});
      }
      if (path === "/api/delete" && request.method === "POST") {
        const body = await request.json();
        const nodes = await readNodes(env);
        if (!Number.isInteger(body.index) || body.index < 0 || body.index >= nodes.length) {
          return json({ ok: false, message: "索引无效，请刷新列表" }, 400);
        }
        // 与页面条目比对，降低使用陈旧列表误删的风险。
        if (typeof body.value === "string" && nodes[body.index] !== body.value) {
          return json({ ok: false, message: "列表已变化，请刷新后重试" }, 409);
        }
        nodes.splice(body.index, 1);
        await env.SUB_DB.put("nodes", JSON.stringify(nodes));
        return json({ ok: true });
      }
      return plain("404", 404);
    } catch (_) {
      // 不输出节点密码、订阅URL或请求体到日志。
      console.log("Worker request failed");
      return json({ ok: false, message: "处理失败，请检查输入格式、KV绑定或稍后重试" }, 500);
    }
  }
};

function parseSubscriptionTraffic(header) {
  const fields = Object.create(null);
  for (const part of String(header || '').split(';')) {
    const match = part.trim().match(/^(upload|download|total|expire)\s*=\s*(\d+(?:\.\d+)?)$/i);
    if (match) {
      const n = Number(match[2]);
      if (Number.isFinite(n) && n >= 0) fields[match[1].toLowerCase()] = n;
    }
  }
  const upload = fields.upload ?? null;
  const download = fields.download ?? null;
  const total = fields.total ?? null;
  const used = upload !== null && download !== null ? upload + download : null;
  const remaining = total !== null && total > 0 && used !== null ? Math.max(0, total - used) : null;
  const expire = fields.expire && fields.expire * 1000 <= 8640000000000000 ? fields.expire : null;
  return { upload, download, total, used, remaining, expire };
}

function json(value, status = 200, extra = {}) {
  return new Response(JSON.stringify(value), { status, headers: { "content-type": "application/json;charset=utf-8", "Cache-Control": "no-store", ...extra } });
}
function plain(value, status = 200) {
  return new Response(value, { status, headers: { "content-type": "text/plain;charset=utf-8", "Cache-Control": "no-store" } });
}
function page(value) {
  return new Response(value, { headers: { "content-type": "text/html;charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer" } });
}
async function readNodes(env) {
  const value = JSON.parse(await env.SUB_DB.get("nodes") || "[]");
  if (!Array.isArray(value) || value.some(item => typeof item !== "string")) throw new Error("Invalid KV data");
  return value;
}

// 登录态用 HMAC 签名，不将管理员密码放入 Cookie。
function cookieValue(cookie, name) {
  for (const part of cookie.split(";")) {
    const index = part.indexOf("=");
    if (index >= 0 && part.slice(0, index).trim() === name) return part.slice(index + 1).trim();
  }
  return "";
}
async function sessionSignature(payload, password) {
  const encoder = new TextEncoder();
  const key = await crypto.subtle.importKey("raw", encoder.encode(password), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const signature = new Uint8Array(await crypto.subtle.sign("HMAC", key, encoder.encode("mihomo-session:" + payload)));
  return Array.from(signature, value => value.toString(16).padStart(2, "0")).join("");
}
async function createSession(password) {
  const nonce = Array.from(crypto.getRandomValues(new Uint8Array(16)), value => value.toString(16).padStart(2, "0")).join("");
  const payload = Math.floor(Date.now() / 1000 + 86400) + "." + nonce;
  return payload + "." + await sessionSignature(payload, password);
}
async function verifySession(token, password) {
  const parts = token.split(".");
  if (parts.length !== 3 || !/^\d+$/.test(parts[0]) || !/^[a-f0-9]{32}$/.test(parts[1]) || !/^[a-f0-9]{64}$/.test(parts[2])) return false;
  const expiry = Number(parts[0]);
  const now = Date.now() / 1000;
  if (expiry <= now || expiry > now + 86460) return false;
  const expected = await sessionSignature(parts[0] + "." + parts[1], password);
  let mismatch = 0;
  for (let i = 0; i < expected.length; i++) mismatch |= expected.charCodeAt(i) ^ parts[2].charCodeAt(i);
  return mismatch === 0;
}

// 新增导入：完整保留对象内的协议参数，不把它们反向转换成分享链接。
function validNode(node) {
  return !!(node && typeof node === "object" && !Array.isArray(node) &&
    typeof node.type === "string" && node.type.trim() &&
    typeof node.server === "string" && node.server.trim() &&
    Number.isInteger(Number(node.port)) && Number(node.port) > 0 && Number(node.port) <= 65535);
}
function parseNodeYaml(text) {
  let steps = 0;
  function tick() { if (++steps > 200000) throw new Error('YAML complexity limit'); }
  function stripComment(s) {
    let quote = '', escaped = false;
    for (let i = 0; i < s.length; i++) {
      const c = s[i];
      if (quote) {
        if (quote === '"' && escaped) { escaped = false; continue; }
        if (quote === '"' && c === '\\') { escaped = true; continue; }
        if (c === quote) { if (quote === "'" && s[i+1] === "'") { i++; continue; } quote = ''; }
      } else if (c === '"' || c === "'") quote = c;
      else if (c === '#' && (i === 0 || /\s/.test(s[i-1]))) return s.slice(0,i).trimEnd();
    }
    return s.trimEnd();
  }
  function splitKey(s) {
    let quote = '', escaped = false, depth = 0;
    for (let i=0;i<s.length;i++) {
      const c=s[i];
      if(quote){if(quote==='"'&&escaped){escaped=false;continue;}if(quote==='"'&&c==='\\'){escaped=true;continue;}if(c===quote){if(quote==="'"&&s[i+1]==="'"){i++;continue;}quote='';}continue;}
      if(c==='"'||c==="'")quote=c;
      else if(c==='{'||c==='[')depth++;
      else if(c==='}'||c===']')depth--;
      else if(c===':'&&depth===0&&(i+1===s.length||/\s/.test(s[i+1])))return [s.slice(0,i).trim(),s.slice(i+1).trim()];
    }
    return null;
  }
  function scalar(s) {
    if (/^[&*!|>]/.test(s) || s === '<<') throw new Error('Unsupported YAML feature');
    if (/^(null|~)$/i.test(s) || s==='') return null;
    if (/^(true|false)$/i.test(s)) return s.toLowerCase()==='true';
    // Preserve leading zeros and large integer identifiers rather than lose data.
    if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:e[+-]?\d+)?$/i.test(s)) {
      const n=Number(s);if(Number.isFinite(n)&&(!Number.isInteger(n)||Number.isSafeInteger(n)))return n;
    }
    return s;
  }
  function flow(source) {
    let p=0;
    function ws(){while(/\s/.test(source[p]||'')&&p<source.length)p++;}
    function quoted(){const q=source[p++];let result='';while(p<source.length){tick();const c=source[p++];if(c===q){if(q==="'"&&source[p]==="'"){result+="'";p++;continue;}return result;}if(c==='\\'&&q==='"'){const escape=source[p++];const escapes={'0':'\0',a:'\x07',b:'\b',t:'\t',n:'\n',v:'\v',f:'\f',r:'\r',e:'\x1b',' ':' ','"':'"','/':'/','\\':'\\',N:'\u0085',_:'\u00a0',L:'\u2028',P:'\u2029'};if(Object.prototype.hasOwnProperty.call(escapes,escape))result+=escapes[escape];else if('xuU'.includes(escape||'?')){const count=escape==='x'?2:escape==='u'?4:8;const hex=source.slice(p,p+count);if(!new RegExp('^[0-9a-fA-F]{'+count+'}$').test(hex))throw new Error('Invalid escape');result+=String.fromCodePoint(parseInt(hex,16));p+=count;}else throw new Error('Unsupported escape');}else result+=c;}throw new Error('Unclosed quote');}
    function value(depth=0){tick();if(depth>48)throw new Error('YAML depth');ws();const c=source[p];if(c==='"'||c==="'")return quoted();if(c==='{'){p++;const out=Object.create(null);ws();while(source[p]!=='}'){if(p>=source.length)throw new Error('Unclosed map');ws();let key;if(source[p]==='"'||source[p]==="'")key=quoted();else{const start=p;while(p<source.length&&source[p]!==':')p++;key=source.slice(start,p).trim();}ws();if(source[p++]!==':'||!key||Object.prototype.hasOwnProperty.call(out,key)||key==='<<')throw new Error('Invalid key');out[key]=value(depth+1);ws();if(source[p]===','){p++;ws();}else if(source[p]!=='}')throw new Error('Expected comma');}p++;return out;}if(c==='['){p++;const out=[];ws();while(source[p]!==']'){if(p>=source.length)throw new Error('Unclosed list');out.push(value(depth+1));ws();if(source[p]===','){p++;ws();}else if(source[p]!==']')throw new Error('Expected comma');}p++;return out;}const start=p;while(p<source.length&&!',]}'.includes(source[p]))p++;const token=source.slice(start,p).trim();return scalar(token);}
    const result=value();ws();if(p!==source.length)throw new Error('Trailing YAML');return result;
  }
  const rows=[];
  let pending='',pendingIndent=0;
  function balance(s){let q='',esc=false,n=0;for(let i=0;i<s.length;i++){const c=s[i];if(q){if(q==='"'&&esc){esc=false;continue;}if(q==='"'&&c==='\\'){esc=true;continue;}if(c===q){if(q==="'"&&s[i+1]==="'"){i++;continue;}q='';}}else if(c==='"'||c==="'")q=c;else if(c==='{'||c==='[')n++;else if(c==='}'||c===']')n--;}if(n<0)throw new Error('Unbalanced YAML');return n>0||!!q;}
  for(const raw of text.replace(/^\uFEFF/,'').split(/\r?\n/)){
    if(/^\s*\t/.test(raw))throw new Error('Tabs in YAML indentation');
    const cleaned=stripComment(raw);if(!cleaned.trim()||/^\s*(---|\.\.\.)\s*$/.test(cleaned))continue;
    const indent=cleaned.length-cleaned.trimStart().length;
    if(pending)pending+=' '+cleaned.trim();else{pending=cleaned.trim();pendingIndent=indent;}
    if(balance(pending))continue;
    rows.push({indent:pendingIndent,text:pending});pending='';
  }
  if(pending)throw new Error('Incomplete YAML');
  let pos=0;
  function keyValue(target,keyRaw,val){let key=keyRaw;if(key.startsWith('"')||key.startsWith("'"))key=flow(key);if(typeof key!=='string'||!key||key==='<<'||Object.prototype.hasOwnProperty.call(target,key))throw new Error('Invalid or duplicate YAML key');target[key]=val;}
  function block(indent,depth=0){tick();if(depth>48)throw new Error('YAML depth');const list=/^-(?:\s|$)/.test(rows[pos].text);const out=list?[]:Object.create(null);
    while(pos<rows.length&&rows[pos].indent===indent){tick();const row=rows[pos++];if(list){if(!/^-(?:\s|$)/.test(row.text))throw new Error('Mixed list/map');const item=row.text.replace(/^-(?:\s|$)/,'').trim();if(!item){out.push(pos<rows.length&&rows[pos].indent>indent?block(rows[pos].indent,depth+1):null);continue;}const pair=splitKey(item);if(pair&&!item.startsWith('{')&&!item.startsWith('[')){const map=Object.create(null);const mapIndent=indent+2;if(pair[1])keyValue(map,pair[0],flow(pair[1]));else keyValue(map,pair[0],pos<rows.length&&rows[pos].indent>mapIndent?block(rows[pos].indent,depth+1):null);if(pos<rows.length&&rows[pos].indent>indent){const continuation=block(rows[pos].indent,depth+1);if(Array.isArray(continuation))throw new Error('Invalid map continuation');for(const k of Object.keys(continuation))keyValue(map,k,continuation[k]);}out.push(map);}else out.push(flow(item));}else{const pair=splitKey(row.text);if(!pair)throw new Error('Expected mapping');let val;if(pair[1])val=flow(pair[1]);else if(pos<rows.length&&(rows[pos].indent>indent||(rows[pos].indent===indent&&/^-(?:\s|$)/.test(rows[pos].text))))val=block(rows[pos].indent,depth+1);else val=null;keyValue(out,pair[0],val);}}
    return out;
  }
  if(!rows.length)return null;
  if(rows.length===1&&/^[{[]/.test(rows[0].text))return flow(rows[0].text);
  const result=block(rows[0].indent);if(pos!==rows.length)throw new Error('Invalid indentation');return result;
}

function parsePastedNodes(raw) {
  const text=String(raw||'').replace(/^\uFEFF/,'').trim();
  const recognized=/^\s*(?:proxies\s*:|name\s*:|type\s*:|server\s*:|mixed-port\s*:)/m.test(text)||/^[\[{]/.test(text)||/^\s*-\s+(?:\{|name\s*:|type\s*:|server\s*:)/m.test(text);
  if(!recognized)return {nodes:[],invalid:0,recognized:false};
  try{
    let data;try{data=JSON.parse(text);}catch(_){
      // 只解析 proxies 块：避免上游 DNS、规则、锚点等无关设置影响节点读取。
      const lines=text.split(/\r?\n/);const section=lines.findIndex(line=>/^proxies\s*:/.test(line));
      let input=text;
      if(section>=0){let end=section+1;while(end<lines.length){const line=lines[end];if(line.trim()&&!/^\s/.test(line)&&!/^#/.test(line)&&!/^-\s/.test(line))break;end++;}input=lines.slice(section,end).join('\n');}
      data=parseNodeYaml(input);
    }
    const items=Array.isArray(data)?data:data&&Array.isArray(data.proxies)?data.proxies:validNode(data)?[data]:null;
    if(!items)throw new Error('No proxies');
    return {nodes:items.filter(validNode),invalid:items.filter(v=>!validNode(v)).length,recognized:true};
  }catch(_){return {nodes:[],invalid:1,recognized:true,error:'YAML解析失败：请检查内容是否截断、缩进、重复键；此单文件版不支持锚点、标签或 |/> 块字符串'};}
}

function stableStringify(value) {
  if (Array.isArray(value)) return "[" + value.map(stableStringify).join(",") + "]";
  if (value && typeof value === "object") return "{" + Object.keys(value).sort().map(key => JSON.stringify(key) + ":" + stableStringify(value[key])).join(",") + "}";
  return JSON.stringify(value);
}
function normalizePrefix(value) {
  const prefix = String(value || "").trim().replace(/[：:]+$/, "").trim();
  if (prefix.length > 100 || /[\r\n\u0000-\u001f]/.test(prefix)) throw new Error("Invalid prefix");
  return prefix;
}
function unpackEntry(value) {
  try {
    const data = JSON.parse(value);
    if (data && data.kind === "mihomo-prefixed-entry-v1" && typeof data.value === "string" && typeof data.prefix === "string") return data;
  } catch (_) {}
  return { value, prefix: "" };
}
function normalizeUAList(value) {
  const values=Array.isArray(value)?value:String(value||'').split(String.fromCharCode(10));
  const list=[...new Set(values.map(v=>String(v).trim()).filter(Boolean))];
  if(list.length>12||list.some(v=>!validUA(v)))throw new Error('UA列表无效：最多12个，每个最多1024字符且不能包含控制字符');
  return list;
}
function packEntry(value, prefix, ua = '', trafficUA = '', vmessTLS = 'inherit', uaList = null) {
  const list = normalizeUAList(uaList && uaList.length ? uaList : ua);
  return prefix || list.length || trafficUA || vmessTLS !== 'inherit' ? JSON.stringify({kind:'mihomo-prefixed-entry-v1',value,prefix,...(list.length?{ua:list[0],uaList:list}:{}),...(trafficUA?{trafficUA}:{}),...(vmessTLS !== 'inherit'?{vmessTLS}:{})}) : value;
}
function applySourceVmessTLS(node, entry) {
  if (node.type !== "vmess" || node.tls !== true) return node;
  if (entry.vmessTLS === "skip") return {...node,"skip-cert-verify":true};
  if (entry.vmessTLS === "verify") return {...node,"skip-cert-verify":false};
  return node;
}
function validUA(ua) {
  return typeof ua === "string" && ua.length <= 1024 && !/[\u0000-\u001f\u007f]/.test(ua) && !/^User-Agent:/i.test(ua);
}
function sourceFilter(node, source) {
  const match=String(source.filterMatch||"").trim(), exclude=String(source.filterExclude||"").trim();
  const name=String(node.name||node.type+"-"+node.server);
  try { if(match && !new RegExp(match,"i").test(name)) return false; if(exclude && new RegExp(exclude,"i").test(name)) return false; } catch (_) { return true; }
  return true;
}
function prefixNode(node, prefix) {
  return prefix ? { ...node, name: prefix + "：" + (node.name || node.type + "-" + node.server) } : node;
}
function storageKey(value) {
  const entry = unpackEntry(value);
  try { const node = JSON.parse(entry.value); if (validNode(node)) return stableStringify({ node, prefix: entry.prefix }); } catch (_) {}
  return stableStringify(entry);
}
function safeBase64Decode(value) {
  try {
    let text = value.replace(/\s/g, "").replace(/-/g, "+").replace(/_/g, "/");
    while (text.length % 4) text += "=";
    return new TextDecoder("utf-8", { fatal: true }).decode(Uint8Array.from(atob(text), ch => ch.charCodeAt(0)));
  } catch (_) { return value; }
}
function extractLinks(raw) {
  let text = String(raw || "").trim();
  if (!text.includes("://")) text = safeBase64Decode(text);
  return [...new Set(text.match(/(?:vless|vmess|trojan|ss|hysteria2|hy2|anytls|mieru|tuic):\/\/[^\s]+/g) || [])];
}

function trafficSummary(records,count){const known=records.filter(completeTraffic);const total=known.reduce((a,r)=>a+r.total,0);const remaining=known.reduce((a,r)=>a+Math.max(0,r.total-r.used),0);return {total,remaining,used:total-remaining,known:known.length,count,complete:count>0&&known.length===count};}
function trafficNoticeNodes(summary,existing){const suffix=summary.complete?'':'（部分统计 '+summary.known+'/'+summary.count+' 来源）';const format=n=>(n/1073741824).toFixed(2)+' GiB';const labels=summary.known?['📊 合计剩余流量：'+format(summary.remaining)+suffix,'📦 合计总流量：'+format(summary.total)+suffix]:['📊 合计剩余流量：数据不足','📦 合计总流量：数据不足'];const names=new Set(existing.map(n=>n.name));return labels.map(label=>{let name=label,i=2;while(names.has(name))name=label+' ('+(i++)+')';names.add(name);return {name,type:'ss',server:'127.0.0.1',port:1,cipher:'aes-128-gcm',password:'display-only',udp:false};});}
async function sourceLogKey(value) {
  const bytes = new TextEncoder().encode(value);
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
  return 'source-log:' + Array.from(digest, b=>b.toString(16).padStart(2,'0')).join('');
}
async function saveSourceLog(env, stored, log) {
  try { await env.SUB_DB.put(await sourceLogKey(stored), JSON.stringify(log), {expirationTtl:604800}); }
  catch (_) { /* 日志写入失败不阻断订阅 */ }
}
function completeTraffic(t) { return !!t && Number.isFinite(t.total) && t.total > 0 && Number.isFinite(t.used) && t.used >= 0; }
async function inspectSourceSingle(stored, origin, env, defaultUA, requestedUA) {
  const entry=unpackEntry(stored);
  const started=Date.now();
  const log={time:started,ms:0,http:null,format:'未知',extracted:0,converted:0,skipped:0,protocols:{},warnings:[],error:null,ua:requestedUA||defaultUA||'mihomo',redirected:false};
  let traffic=null;
  const finish=(nodes=[])=>{log.ms=Date.now()-started;return {nodes,traffic,log};};
  try {
    const target=new URL(entry.value);
    if(!['http:','https:'].includes(target.protocol)){log.error='不是HTTP/HTTPS订阅';return finish();}
    if(target.origin===origin&&(target.pathname===SUB_PATH||target.pathname===LOCAL_PATH)){log.error='来源指向自身聚合订阅';return finish();}
    const response=await fetch(entry.value,{headers:{'User-Agent':log.ua,'Accept':'text/plain, text/yaml, application/json, */*'},signal:AbortSignal.timeout(15000)});
    log.http=response.status;log.redirected=response.redirected;
    if(!response.ok){log.error='上游返回HTTP '+response.status;if(response.body)try{await response.body.cancel();}catch(_){}return finish();}
    traffic=parseSubscriptionTraffic(response.headers.get('subscription-userinfo'));
    const text=(await response.text()).trim();
    if(!text){log.error='上游返回空内容';return finish();}
    if(/^\s*(?:<!doctype html|<html)/i.test(text)){log.format='HTML';log.error='上游返回网页而非节点订阅，可能是登录页或访问验证页';return finish();}
    let candidates=[];
    if(/^\s*proxies\s*:/m.test(text)||/^[\[{]/.test(text)) {
      log.format='YAML / JSON';
      const parsed=parsePastedNodes(text);
      candidates=parsed.nodes;log.skipped+=parsed.invalid||0;
      if(parsed.error)log.error=parsed.error;
    } else {
      const decoded=text.includes('://')?text:safeBase64Decode(text);
      log.format=decoded===text?'明文链接 / 未知':'Base64链接';
      candidates=extractLinks(text);
      const counts=Object.create(null);
      for(const m of decoded.matchAll(/\b([a-z][a-z0-9+.-]*):\/\/[^\s]+/gi)){const p=m[1].toLowerCase();counts[p]=(counts[p]||0)+1;}
      log.detectedProtocols=counts;
      const allowed=['vless','vmess','trojan','ss','hysteria2','hy2','anytls','mieru','tuic'];
      for(const [protocol,count] of Object.entries(counts))if(!allowed.includes(protocol)&&!['http','https'].includes(protocol))log.warnings.push('未支持的链接协议 '+protocol+'：'+count+' 条');
    }
    log.extracted=candidates.length;
    const nodes=[];
    for(const candidate of candidates){
      try{
        const node=typeof candidate==='string'?parseShareLink(candidate):candidate;
        if(!validNode(node))throw new Error('Invalid node');
        nodes.push(prefixNode(applySourceVmessTLS(node,entry),entry.prefix));
        log.protocols[node.type]=(log.protocols[node.type]||0)+1;
        if(/客户端.{0,3}不支持|client.{0,3}not supported/i.test(node.name||''))log.warnings.push('上游节点名称包含“客户端不支持”；这是上游提示，不是本脚本的协议检测结果');
      }catch(_){log.skipped++;}
    }
    log.vmessTLS=entry.vmessTLS || "inherit";
    log.converted=nodes.length;
    log.warnings=[...new Set(log.warnings)];
    if(!nodes.length&&!log.error)log.error='没有得到可用节点：响应格式不支持、节点参数异常或返回的不是有效订阅';
    return finish(nodes);
  } catch(error){log.error=error&&['TimeoutError','AbortError'].includes(error.name)?'上游请求超时（15秒）':'上游请求或解析异常（未记录URL及原始响应，避免泄露凭证）';return finish();}
}

// All subscription requests use globalUAs(env). Legacy per-source fields are retained only for storage compatibility.
function sourceUAs(entry) {
  const nodeList = entry.uaList && entry.uaList.length ? entry.uaList : entry.ua ? [entry.ua] : [];
  const list = normalizeUAList([...nodeList, ...(entry.trafficUA ? [entry.trafficUA] : [])]);
  return list.length ? list : ['mihomo'];
}
async function globalUAs(env) {
  const saved=await env.SUB_DB.get('settings:globalUAList');
  if(saved!==null){const list=normalizeUAList(JSON.parse(saved));if(list.length)return list;}
  const legacy=await env.SUB_DB.get('settings:upstreamUA');
  return legacy?normalizeUAList(legacy):['mihomo','clash-verge/v2.3.5','clash.meta','clash'];
}
async function getUpstreamUA(env) { return (await globalUAs(env))[0]; }
async function trafficCacheKey(stored) { return (await sourceLogKey(stored)) + ':traffic'; }
async function cacheTraffic(env, stored, data) {
  if (!completeTraffic(data)) return;
  try { await env.SUB_DB.put(await trafficCacheKey(stored), JSON.stringify(data), {expirationTtl:604800}); } catch (_) {}
}
function trafficState(traffic) {
  if (completeTraffic(traffic)) return '完整流量信息';
  return traffic && Object.values(traffic).some(v=>v!==null) ? '流量数据不完整' : '未提供流量信息';
}
async function queryTrafficCandidates(stored, origin, env) {
  const entry=unpackEntry(stored), attempts=[];
  const target=new URL(entry.value);
  if(!['http:','https:'].includes(target.protocol) || (target.origin===origin&&(target.pathname===SUB_PATH||target.pathname===LOCAL_PATH))) throw new Error('Invalid source');
  for(const ua of await globalUAs(env)) {
    const attempt={ua,http:null,state:''};attempts.push(attempt);
    try {
      const response=await fetch(entry.value,{headers:{'User-Agent':ua,'Accept':'text/plain, text/yaml, application/json, */*'},signal:AbortSignal.timeout(15000)});
      attempt.http=response.status;
      const header=response.headers.get('subscription-userinfo');
      if(response.body)try{await response.body.cancel();}catch(_){}
      if(!response.ok){attempt.state='HTTP '+response.status;continue;}
      const traffic=parseSubscriptionTraffic(header);
      attempt.state=trafficState(traffic);
      if(completeTraffic(traffic)) {
        const data={ok:true,provided:true,...traffic,checkedAt:Date.now(),selectedUA:ua,attempts};
        await cacheTraffic(env,stored,data);
        return data;
      }
    }catch(_){attempt.state='请求超时或网络异常';}
  }
  return {ok:true,provided:false,checkedAt:Date.now(),selectedUA:null,attempts,message:'所有候选UA均未返回可计算的完整流量信息'};
}
async function fillSourceTraffic(stored, origin, env, defaultUA, inspected) {
  // inspectSource already reuses traffic headers from all candidate responses.
  return inspected;
}
async function inspectSource(stored, origin, env, defaultUA) {
  const started=Date.now(), attempts=[], results=[];
  let best=null;
  for(const ua of await globalUAs(env)) {
    const result=await inspectSourceSingle(stored,origin,env,'mihomo',ua);
    results.push(result);
    attempts.push({ua,http:result.log.http,extracted:result.log.extracted,converted:result.log.converted,skipped:result.log.skipped,protocols:result.log.protocols,error:result.log.error,trafficState:trafficState(result.traffic)});
    if(!best || result.nodes.length>best.nodes.length)best=result;
  }
  const trafficResult=completeTraffic(best.traffic)?best:results.find(result=>completeTraffic(result.traffic));
  best.log.uaAttempts=attempts;
  best.log.selectedUA=best.log.ua;
  best.log.uaSelection='按转换成功节点数最多选择；相同数量使用候选列表中靠前的UA';
  best.log.ms=Date.now()-started;
  if(trafficResult) {
    const traffic=trafficResult.traffic;
    best.traffic=traffic;
    best.log.trafficCheck={state:'从候选响应中取得完整流量信息',ua:trafficResult.log.ua,attempts:attempts.map(a=>({ua:a.ua,http:a.http,state:a.trafficState}))};
    await cacheTraffic(env,stored,{ok:true,provided:true,...traffic,checkedAt:Date.now(),selectedUA:trafficResult.log.ua,attempts:best.log.trafficCheck.attempts});
  }else{
    best.log.trafficCheck={state:'所有候选UA均未返回完整流量信息',ua:null,attempts:attempts.map(a=>({ua:a.ua,http:a.http,state:a.trafficState}))};
  }
  return best;
}

async function markMobileRefreshRequest(env){
  const key='mobile:refresh-request:v1';
  const now=Date.now();
  const current=JSON.parse(await env.SUB_DB.get(key)||'null');
  // A 30 second window coalesces repeated proxy refresh requests.
  if(current&&now-current.time<30000)return current;
  const next={time:now};
  await env.SUB_DB.put(key,JSON.stringify(next),{expirationTtl:90});
  return next;
}

async function subscription(url, env, localOnly = false) {
  const items = localOnly ? [] : await readNodes(env);
  const upstreamUA = localOnly ? "" : await getUpstreamUA(env);
  const all = [];
  const trafficRecords=[];const trafficSources=new Set();
  const mobileTrafficReport=[];
  let failedSources = 0, invalid = 0;
  for (const stored of items) {
    const entry = unpackEntry(stored);
    const item = entry.value;
    const append = values => {
      for (const value of values) {
        try {
          const node = typeof value === "string" ? parseShareLink(value) : value;
          if (!validNode(node)) throw new Error("Invalid node");
          if(sourceFilter(node, entry)) if (sourceFilter(node, entry)) all.push(prefixNode(node, entry.prefix));
        } catch (_) { invalid++; }
      }
    };
    if (/^https?:\/\//.test(item)) {
      const countTraffic=!trafficSources.has(item);trafficSources.add(item);
      const inspected=await fillSourceTraffic(stored,url.origin,env,upstreamUA,await inspectSource(stored,url.origin,env,upstreamUA));
      await saveSourceLog(env,stored,inspected.log);
      if(countTraffic && inspected.traffic)trafficRecords.push(inspected.traffic);
      all.push(...inspected.nodes);
      invalid+=inspected.log.skipped;
      if(!inspected.nodes.length)failedSources++;
    } else {
      // 新保存的JSON节点与原来的分享链接可以同时存在。
      try {
        const node = JSON.parse(item);
        if (validNode(node)) { append([node]); continue; }
      } catch (_) {}
      append([item]);
    }
  }
  // Mobile sources are snapshots only: never fetch their upstream URLs here.
  const mobileSources=localOnly?await readMobileSources(env):[];
  for(const source of mobileSources){
    trafficSources.add('mobile:'+source.id);
    try{
      const snapshot=await latestMobileSnapshot(env,source.id);
      if(!snapshot||!Array.isArray(snapshot.nodes)||!snapshot.nodes.length){failedSources++;mobileTrafficReport.push({label:source.prefix||'手机来源',included:false,reason:'尚无节点快照'});continue;}
      for(const node of snapshot.nodes){if(validNode(node))if(sourceFilter(node,source))if(sourceFilter(node,source))all.push(prefixNode(node,source.prefix));else invalid++;}
      invalid+=snapshot.skipped||0;
      if(completeTraffic(snapshot.traffic))trafficRecords.push(snapshot.traffic);
      mobileTrafficReport.push({label:source.prefix||"手机来源",included:completeTraffic(snapshot.traffic),reason:completeTraffic(snapshot.traffic)?"已计入":"快照缺少完整流量，需上传响应头或填写总量/剩余",traffic:snapshot.traffic||null,trafficUpdatedAt:snapshot.trafficUpdatedAt||snapshot.uploadedAt,carriedForward:!!snapshot.trafficCarriedForward});
    }catch(_){failedSources++;}
  }
  const result = convertNodes(all);
  invalid += result.skipped;
  if (!result.proxies.length) return plain("没有可输出的节点。请检查导入内容或远程订阅。失败来源：" + failedSources + "；未识别条目：" + invalid, 502);
  const summary=trafficSummary(trafficRecords,trafficSources.size);
  const includedMobile=mobileTrafficReport.filter(r=>r.included).length;
  const report={checkedAt:Date.now(),total:summary.total,remaining:summary.remaining,known:summary.known,count:summary.count,mobileKnown:includedMobile,mobileCount:mobileSources.length,mobile:mobileTrafficReport};
  try{await env.SUB_DB.put("traffic:aggregate-report:v1",JSON.stringify(report));}catch(_){}
  const notices=trafficNoticeNodes(summary,result.proxies);
  const trafficHeader=summary.complete?{"subscription-userinfo":"upload=0; download="+Math.round(summary.used)+"; total="+Math.round(summary.total)}:{};
  return new Response("# Mobile traffic included: "+includedMobile+"/"+mobileSources.length+" sources\n"+buildMihomo(result.proxies, invalid, failedSources,notices), {
    headers: {
      "content-type": "text/yaml;charset=utf-8",
      "Cache-Control": "no-store",
      "Profile-Update-Interval": "24",
      ...trafficHeader,
      "Profile-Title": "Mihomo Aggregated Subscription"
    }
  });
}

// 补齐原脚本缺少的分享链接转换器。
// 通用URI参数可转换；各服务商私有格式不保证兼容，无法解析的会计入 skipped。
function decodePart(value) { try { return decodeURIComponent(value); } catch (_) { return value; } }
function truthy(value) { return /^(1|true|yes)$/i.test(String(value || "")); }
function firstParam(query, names) {
  for (const name of names) { const value = query.get(name); if (value !== null && value !== "") return value; }
  return "";
}
function applyTransport(node, query) {
  const security = query.get("security");
  if (security === "tls" || security === "reality" || truthy(query.get("tls"))) node.tls = true;
  const sni = firstParam(query, ["sni", "servername", "peer"]);
  if (sni) node[node.type === "trojan" || node.type === "anytls" || node.type === "hysteria2" ? "sni" : "servername"] = sni;
  const fingerprint = firstParam(query, ["fp", "client-fingerprint"]);
  if (fingerprint) node["client-fingerprint"] = fingerprint;
  const insecure = firstParam(query, ["allowInsecure", "insecure", "skip-cert-verify"]);
  if (insecure !== "") node["skip-cert-verify"] = truthy(insecure);
  const alpn = query.get("alpn");
  if (alpn) node.alpn = alpn.split(",").map(value => value.trim()).filter(Boolean);
  const publicKey = firstParam(query, ["pbk", "public-key"]);
  if (security === "reality" || publicKey) {
    if (!publicKey) throw new Error("Missing Reality public key");
    node.tls = true;
    node["reality-opts"] = { "public-key": publicKey };
    const shortId = firstParam(query, ["sid", "short-id"]);
    if (shortId) node["reality-opts"]["short-id"] = shortId;
    if (!node["client-fingerprint"]) node["client-fingerprint"] = "chrome";
  }
  const network = firstParam(query, ["type", "network"]);
  if (network && network !== "tcp") node.network = network;
  if (network === "ws") {
    node["ws-opts"] = { path: query.get("path") || "/" };
    if (query.get("host")) node["ws-opts"].headers = { Host: query.get("host") };
  } else if (network === "grpc") {
    node["grpc-opts"] = { "grpc-service-name": firstParam(query, ["serviceName", "service-name", "path"]) };
  } else if (network === "http" || network === "h2") {
    const options = { path: network === "http" ? [query.get("path") || "/"] : query.get("path") || "/" };
    const host = query.get("host");
    if (host) {
      if (network === "h2") options.host = host.split(",");
      else options.headers = { Host: host.split(",") };
    }
    node[network === "h2" ? "h2-opts" : "http-opts"] = options;
  }
  const flow = query.get("flow");
  if (flow && node.type === "vless") node.flow = flow;
}
function parseShareLink(link) {
  if (link.startsWith("tuic://")) return parseTuic(link);
  if (link.startsWith("vmess://")) return parseVmess(link);
  if (link.startsWith("ss://")) return parseSS(link);
  const uri = new URL(link);
  const protocol = uri.protocol.slice(0, -1);
  const type = protocol === "hy2" ? "hysteria2" : protocol;
  if (!["vless", "trojan", "hysteria2", "anytls", "mieru"].includes(type)) throw new Error("Unknown protocol");
  const node = {
    name: decodePart(uri.hash.slice(1)) || type + "-" + uri.hostname,
    type,
    server: uri.hostname.replace(/^\[|\]$/g, ""),
    port: Number(uri.port || (type === "mieru" ? 0 : 443))
  };
  const user = decodePart(uri.username);
  const password = decodePart(uri.password);
  if (type === "vless") {
    if (!user) throw new Error("Missing UUID");
    node.uuid = user;
    node.udp = true;
  } else if (type === "mieru") {
    // 标准形式：mieru://用户名:密码@服务器:端口?transport=TCP#名称
    // 私有编码形式（例如 mieru://base64数据）不在本转换器支持范围内。
    if (!user || !password) throw new Error("Unsupported mieru URI");
    node.username = user;
    node.password = password;
    node.transport = (uri.searchParams.get("transport") || "TCP").toUpperCase();
    if (!["TCP", "UDP"].includes(node.transport)) throw new Error("Unsupported mieru transport");
    return node;
  } else {
    node.password = password ? user + ":" + password : user;
    if (!node.password) throw new Error("Missing password");
    if (type === "trojan") node.udp = true;
  }
  applyTransport(node, uri.searchParams);
  if (type === "trojan" || type === "anytls") {
    // 这些协议自身使用TLS，不输出多余的通用tls/network字段给AnyTLS。
    if (type === "anytls") delete node.tls;
  }
  if (type === "hysteria2") {
    delete node.tls;
    const query = uri.searchParams;
    const obfs = query.get("obfs");
    if (obfs && obfs !== "none") node.obfs = obfs;
    const obfsPassword = firstParam(query, ["obfs-password", "obfsParam"]);
    if (obfsPassword) node["obfs-password"] = obfsPassword;
    const ports = firstParam(query, ["mport", "ports"]);
    if (ports) node.ports = ports;
    for (const key of ["up", "down"]) if (query.get(key)) node[key] = query.get(key);
  }
  return node;
}
// TUIC v5 URI: tuic://uuid:password@server:port?参数#名称
function parseTuic(link) {
  const uri = new URL(link);
  const q = uri.searchParams;
  const uuid = decodePart(uri.username);
  const password = decodePart(uri.password);
  if (!uuid || !password || !uri.hostname || !uri.port) throw new Error("Invalid TUIC v5 URI");
  const node = {
    name: decodePart(uri.hash.slice(1)) || "tuic-" + uri.hostname,
    type: "tuic",
    server: uri.hostname.replace(/^\[|\]$/g, ""),
    port: Number(uri.port),
    uuid, password, udp: true
  };
  const sni = firstParam(q, ["sni", "servername", "peer"]);
  if (sni) node.sni = sni;
  const alpn = q.get("alpn");
  if (alpn) node.alpn = alpn.split(",").map(value => value.trim()).filter(Boolean);
  const insecure = firstParam(q, ["allow_insecure", "allowInsecure", "insecure", "skip-cert-verify", "skip_cert_verify"]);
  if (insecure !== "") {
    if (!/^(?:0|1|true|false|yes|no)$/i.test(insecure)) throw new Error("Invalid TUIC insecure flag");
    node["skip-cert-verify"] = truthy(insecure);
  }
  const congestion = firstParam(q, ["congestion_control", "congestion-controller", "congestion_controller", "congestion-control"]);
  if (congestion) {
    if (!["bbr", "cubic", "new_reno"].includes(congestion)) throw new Error("Invalid TUIC congestion controller");
    node["congestion-controller"] = congestion;
  }
  const relay = firstParam(q, ["udp_relay_mode", "udp-relay-mode"]);
  if (relay) {
    if (!["native", "quic"].includes(relay)) throw new Error("Invalid TUIC UDP relay mode");
    node["udp-relay-mode"] = relay;
  }
  for (const [field, aliases] of [
    ["disable-sni", ["disable_sni", "disable-sni"]],
    ["reduce-rtt", ["reduce_rtt", "reduce-rtt"]],
    ["fast-open", ["fast_open", "fast-open"]]
  ]) {
    const value = firstParam(q, aliases);
    if (value !== "") {
      if (!/^(?:0|1|true|false|yes|no)$/i.test(value)) throw new Error("Invalid TUIC flag");
      node[field] = truthy(value);
    }
  }
  return node;
}

function parseVmess(link) {
  const encoded = link.slice(8).split("#")[0];
  const data = JSON.parse(safeBase64Decode(encoded));
  if (!data.id || !data.add) throw new Error("Invalid VMess");
  const node = {
    name: data.ps || "vmess-" + data.add,
    type: "vmess", server: data.add, port: Number(data.port),
    uuid: data.id, alterId: Number(data.aid || 0), cipher: data.scy || "auto", udp: true
  };
  const query = new URLSearchParams();
  if (data.tls === "tls" || data.tls === true || data.tls === "1" || data.tls === 1 || data.tls === "true") query.set("security", "tls");
  if (data.sni || data.servername || (data.host && query.get("security"))) query.set("sni", data.sni || data.servername || data.host);
  if (data.fp || data["client-fingerprint"]) query.set("fp", data.fp || data["client-fingerprint"]);
  if (data.alpn) query.set("alpn", Array.isArray(data.alpn) ? data.alpn.join(",") : data.alpn);
  if (data.net) query.set("type", data.net);
  if (data.path) query.set("path", data.path);
  if (data.host) query.set("host", data.host);
  if (data.net === "grpc") query.set("serviceName", data.path || "");
  // Preserve explicitly supplied certificate policy; false/0 must not be lost.
  // Precedence: canonical Mihomo field, then common share-link aliases.
  for (const key of ["skip-cert-verify", "skipCertVerify", "skip_cert_verify", "allowInsecure", "allow_insecure", "insecure"]) {
    if (!Object.prototype.hasOwnProperty.call(data, key) || data[key] === null || data[key] === "") continue;
    const value = data[key];
    if (typeof value !== "boolean" && value !== 0 && value !== 1 && !/^(?:true|false|0|1|yes|no)$/i.test(String(value))) throw new Error("Invalid VMess certificate flag");
    query.set("allowInsecure", String(value));
    break;
  }
  applyTransport(node, query);
  return node;
}
function parseSS(link) {
  let content = link.slice(5);
  const hashAt = content.indexOf("#");
  const name = hashAt >= 0 ? decodePart(content.slice(hashAt + 1)) : "";
  if (hashAt >= 0) content = content.slice(0, hashAt);
  const queryAt = content.indexOf("?");
  const query = new URLSearchParams(queryAt >= 0 ? content.slice(queryAt + 1) : "");
  if (queryAt >= 0) content = content.slice(0, queryAt);
  if (!content.includes("@")) content = safeBase64Decode(decodePart(content));
  const at = content.lastIndexOf("@");
  if (at < 1) throw new Error("Invalid Shadowsocks");
  let auth = decodePart(content.slice(0, at));
  if (!auth.includes(":")) auth = safeBase64Decode(auth);
  const colon = auth.indexOf(":");
  if (colon < 1) throw new Error("Missing cipher");
  const endpoint = new URL("http://" + content.slice(at + 1).replace(/\/$/, ""));
  const node = {
    name: name || "ss-" + endpoint.hostname,
    type: "ss", server: endpoint.hostname.replace(/^\[|\]$/g, ""), port: Number(endpoint.port || 80),
    cipher: auth.slice(0, colon), password: auth.slice(colon + 1), udp: true
  };
  const plugin = query.get("plugin");
  if (plugin) {
    const parts = plugin.split(";");
    const pluginName = parts.shift();
    const options = {};
    for (const part of parts) {
      const index = part.indexOf("=");
      if (index >= 0) options[part.slice(0, index)] = part.slice(index + 1);
      else if (part) options[part] = true;
    }
    if (pluginName === "obfs-local" || pluginName === "simple-obfs") {
      node.plugin = "obfs";
      node["plugin-opts"] = { mode: options.obfs || "http" };
      if (options["obfs-host"]) node["plugin-opts"].host = options["obfs-host"];
    } else if (pluginName === "v2ray-plugin") {
      node.plugin = pluginName;
      node["plugin-opts"] = options;
    } else throw new Error("Unsupported SS plugin");
  }
  return node;
}
function convertNodes(items) {
  const proxies = [], seen = new Set();
  const names = new Set(["tkorr", "DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE", "GLOBAL"]);
  let skipped = 0;
  for (const item of items) {
    try {
      const node = typeof item === "string" ? parseShareLink(item) : { ...item };
      if (!validNode(node)) throw new Error("Invalid node");
      node.port = Number(node.port);
      // 仅完全相同（含名称）的节点去重，不擅自删除公告或合并别名。
      const identity = stableStringify(node);
      if (seen.has(identity)) continue;
      seen.add(identity);
      const base = String(node.name || node.type + "-" + node.server).trim() || "未命名节点";
      let name = base, suffix = 2;
      while (names.has(name)) name = base + " (" + suffix++ + ")";
      names.add(name);
      node.name = name;
      proxies.push(node);
    } catch (_) { skipped++; }
  }
  return { proxies, skipped };
}
function buildMihomo(proxies, skipped = 0, failed = 0, notices=[]) {
  return [
    "# Skipped unsupported or malformed nodes: " + skipped,
    "# Failed remote sources: " + failed,
    "mixed-port: 7890", "allow-lan: false", "mode: rule", 'log-level: "warning"', "ipv6: false",
    "proxies:", ...[...notices,...proxies].map(node => "  - " + JSON.stringify(node)),
    "proxy-groups:", "  - " + JSON.stringify({ name: "tkorr", type: "select", proxies: [...proxies.map(node => node.name), ...notices.map(node=>node.name), "REJECT"] }),
    "rules:", '  - "MATCH,tkorr"', ""
  ].join("\n");
}
function toMihomo(items) {
  const result = convertNodes(items);
  return buildMihomo(result.proxies, result.skipped);
}

function loginHtml() {
  return `<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Mihomo Sub 登录</title><style>
body{margin:0;background:#0f1115;color:#fff;font-family:sans-serif;display:flex;justify-content:center;align-items:center;min-height:100vh}.box{width:min(340px,82vw);background:#1b1f27;padding:24px;border-radius:18px}input{width:100%;box-sizing:border-box;padding:14px;margin-top:12px;border:0;border-radius:12px;background:#2a2f3a;color:#fff}button{width:100%;padding:14px;margin-top:18px;border:0;border-radius:12px;background:#00a74c;color:#fff;cursor:pointer}#msg{color:#ffb4a9;min-height:20px}
</style></head><body><form class="box" id="form"><h2>Mihomo Sub</h2><input id="u" autocomplete="username" placeholder="用户名" required><input id="p" type="password" autocomplete="current-password" placeholder="密码" required><button>登录</button><p id="msg">登录页面已加载。如果点击登录没有反应且此文字不变，说明页面 JavaScript 未执行。请在外部浏览器打开并允许 JavaScript。</p></form><script>
document.getElementById('msg').textContent='登录检查版 v2 已加载';
document.getElementById('form').onsubmit=async function(e){
  e.preventDefault();
  const msg=document.getElementById('msg');
  const button=this.querySelector('button');
  button.disabled=true;
  msg.textContent='正在验证用户名和密码…';
  const controller=new AbortController();
  const timer=setTimeout(function(){controller.abort();},20000);
  try{
    if(location.protocol!=='https:')throw new Error('请使用 HTTPS 地址登录；安全 Cookie 无法用于普通 HTTP。');
    const res=await fetch('/login',{method:'POST',credentials:'same-origin',cache:'no-store',signal:controller.signal,headers:{'content-type':'application/json'},body:JSON.stringify({username:document.getElementById('u').value,password:document.getElementById('p').value})});
    let data;try{data=await res.json();}catch(_){throw new Error('登录接口没有返回 JSON（HTTP '+res.status+'）。请检查 Cloudflare Access、WAF 或 Worker 路由。');}
    if(!res.ok||!data.ok)throw new Error(data.message||'登录失败，HTTP '+res.status);
    msg.textContent='密码正确，正在检查登录 Cookie…';
    const check=await fetch('/api/session',{credentials:'same-origin',cache:'no-store',signal:controller.signal});
    let session;try{session=await check.json();}catch(_){throw new Error('登录检查接口返回异常，请确认完整部署了 v2 脚本。');}
    if(!check.ok||!session.ok)throw new Error('密码正确，但登录 Cookie 未通过验证。请在外部浏览器直接打开 HTTPS 域名，清除此站点 Cookie 后重试，并检查浏览器是否禁用了 Cookie。');
    msg.textContent='登录成功，正在进入管理页面…';
    location.replace('/?login=success');
  }catch(error){msg.textContent=error.name==='AbortError'?'请求超过20秒，请检查网络或 Cloudflare 访问限制。':error.message;}
  finally{clearTimeout(timer);button.disabled=false;}
};
</script></body></html>`;
}
function html(origin) {
  const sub = JSON.stringify(origin + SUB_PATH).replace(/</g, "\\u003c");
  return `<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Mihomo 聚合订阅</title><style>
body{margin:0;padding:20px;background:#0f1115;color:#fff;font-family:sans-serif;max-width:1000px;margin-inline:auto}textarea{width:100%;height:230px;padding:14px;box-sizing:border-box;background:#1b1f27;border:1px solid #343a46;border-radius:12px;color:#fff;font-family:monospace}button{padding:10.8px 16.2px;border:0;border-radius:12px;background:#00a74c;color:#fff;cursor:pointer;margin-top:12px;margin-right:10px}button:disabled{opacity:.5;cursor:wait}.card{background:#1b1f27;padding:14px;border-radius:14px;margin-top:14px}.name{font-weight:bold;cursor:pointer;word-break:break-all}.node{display:none;white-space:pre-wrap;word-break:break-all;margin-top:12px;background:#111;padding:12px;border-radius:10px}.sub{background:#111;padding:12px;border-radius:12px;margin:20px 0;word-break:break-all}.hint{color:#b4bdca;line-height:1.7}.tls-box{flex-direction:row!important;flex-wrap:wrap!important;align-items:center!important;gap:6px!important}.tls-box label{flex:0 0 100%!important;width:100%!important}.tls-box select{flex:1 1 auto!important;min-width:0!important;width:auto!important;box-sizing:border-box!important;margin:4px 0!important}.tls-box button{flex:0 0 auto!important;width:auto!important;box-sizing:border-box!important;margin:4px 0!important}@media(max-width:600px){.tls-box{flex-direction:row!important;align-items:center!important;flex-wrap:wrap!important}.tls-box label{flex:0 0 100%!important}.tls-box select{flex:1 1 0!important;width:auto!important}.tls-box button{flex:0 0 auto!important;width:auto!important}}#status{white-space:pre-wrap;line-height:1.7;color:#9be7b3}
</style></head><body><nav><strong>CF直接拉取</strong> · <a href="/mobile" style="color:#70dcc7">手机拉取与上传</a></nav><h2>Mihomo 聚合订阅</h2><div class="card"><label for="globalUA">全局候选 UA（节点与流量共用，每行一个）</label><textarea id="globalUA" maxlength="13000" style="height:96px;min-height:80px;resize:vertical;margin-top:10px"></textarea><button id="saveGlobalUA">保存全局 UA</button><p id="globalUAMessage" role="status" class="hint"></p></div><div class="sub">订阅地址：<span id="subText">********</span><br><button id="copy">复制订阅</button><button id="show">显示 / 隐藏订阅地址</button></div><p class="hint">支持原有节点链接和远程订阅地址。也可直接粘贴整段 Mihomo 配置：支持常见流式和多行 YAML，保留嵌套参数。节点内的锚点、标签及块字符串暂不支持。</p><label for="prefix">本次添加的名称前缀（可选）：</label><input id="prefix" maxlength="100" placeholder="例如 teto → teto：香港🇭🇰" style="display:block;box-sizing:border-box;width:100%;padding:12px;margin:10px 0;background:#1b1f27;color:#fff;border:1px solid #343a46;border-radius:10px"><textarea id="links" style="height:115px;min-height:115px;resize:vertical" placeholder="粘贴节点链接、订阅地址或整段配置"></textarea><br><button id="add">添加 / 批量识别</button><button id="refresh">刷新列表</button><p id="status" role="status"></p><div class="card"><label><input type="checkbox" id="selectAll"> 全选 / 取消全选</label><span id="selectedCount" style="margin-left:12px">已选 0 个</span><br><input id="batchPrefix" maxlength="100" placeholder="所选条目的新前缀，留空清除" style="padding:12px;margin-top:12px;background:#111;color:#fff;border:1px solid #343a46;border-radius:10px"><button id="setPrefix">批量设置前缀</button><button id="deleteSelected" style="background:#b33939">批量删除所选</button><p class="hint">节点和远程订阅地址均作为条目管理；删除订阅地址会移除该来源，不会删除上游服务中的节点。</p></div><div id="list"></div><script>
const SUB_URL=${sub};
const statusEl=document.getElementById('status');
async function loadGlobalUA(){try{const data=await api('/api/settings');document.getElementById('globalUA').value=data.uaList.join(String.fromCharCode(10));}catch(error){document.getElementById('globalUAMessage').textContent=error.message;}}
document.getElementById('saveGlobalUA').onclick=async function(){this.disabled=true;try{const data=await api('/api/settings',{uaList:document.getElementById('globalUA').value});document.getElementById('globalUA').value=data.uaList.join(String.fromCharCode(10));document.getElementById('globalUAMessage').textContent=data.message;}catch(error){document.getElementById('globalUAMessage').textContent=error.message;}finally{this.disabled=false;}};
loadGlobalUA();
async function api(path,body){const res=await fetch(path,body===undefined?{}:{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});if(res.status===401){location.href='/login';throw new Error('请重新登录');}const data=await res.json();if(!res.ok)throw new Error(data.message||'请求失败');return data;}
document.getElementById('copy').onclick=async function(){try{await navigator.clipboard.writeText(SUB_URL);statusEl.textContent='订阅地址已复制';}catch(_){statusEl.textContent='自动复制失败，请显示订阅地址后手动复制';}};
document.getElementById('show').onclick=function(){const el=document.getElementById('subText');el.textContent=el.textContent==='********'?SUB_URL:'********';};
function entryInfo(value){try{const data=JSON.parse(value);if(data&&data.kind==='mihomo-prefixed-entry-v1'&&typeof data.value==='string')return data;}catch(_){}return {value:value,prefix:''};}
function nodeName(stored){const entry=entryInfo(stored);return (entry.prefix?entry.prefix+'：':'')+baseNodeName(entry.value);}
function baseNodeName(value){try{const node=JSON.parse(value);if(node&&node.type&&node.server)return node.name||node.type+' - '+node.server;}catch(_){}const name=value.split('#')[1];if(name){try{return decodeURIComponent(name);}catch(_){return name;}}return value.startsWith('http')?'远程订阅：'+new URL(value).hostname:value.split('://')[0];}
function formatBytes(value){if(value===0)return '0 B';const units=['B','KiB','MiB','GiB','TiB','PiB'];const index=Math.max(0,Math.min(Math.floor(Math.log(value)/Math.log(1024)),units.length-1));return (value/Math.pow(1024,index)).toFixed(2)+' '+units[index];}
let currentItems=[];
const selectedItems=new Set();
function updateSelection(){
  const total=currentItems.length;
  const count=selectedItems.size;
  document.getElementById('selectedCount').textContent='已选 '+count+' / '+total+' 个';
  const all=document.getElementById('selectAll');
  all.checked=total>0&&count===total;
  all.indeterminate=count>0&&count<total;
  document.getElementById('deleteSelected').disabled=count===0;
}
async function load(){
  const data=await api('/api/list');
  currentItems=data;
  selectedItems.clear();
  const box=document.getElementById('list');box.replaceChildren();
  data.forEach(function(value,index){
    const card=document.createElement('div');card.className='card';
    const heading=document.createElement('div');heading.style.cssText='display:flex;align-items:flex-start;gap:8px';
    const checkbox=document.createElement('input');checkbox.type='checkbox';checkbox.className='item-check';checkbox.dataset.index=String(index);checkbox.style.cssText='margin:3px 0 0;flex:0 0 auto';
    checkbox.onchange=function(){if(this.checked)selectedItems.add(index);else selectedItems.delete(index);updateSelection();};
    const title=document.createElement('div');title.className='name';title.textContent=(index+1)+'. '+nodeName(value);title.style.flex='1';
    const detail=document.createElement('div');detail.className='node';detail.textContent=entryInfo(value).value;
    title.onclick=function(){detail.style.display=detail.style.display==='block'?'none':'block';};
    heading.append(checkbox,title);
    const button=document.createElement('button');button.textContent='删除';
    button.onclick=async function(){if(!confirm('确定删除此条目？'))return;try{await api('/api/delete',{index:index,value:value});await load();statusEl.textContent='已删除';}catch(error){statusEl.textContent=error.message;}};
    const entry=entryInfo(value);
    const editPrefix=document.createElement('button');editPrefix.textContent='设置前缀';
    editPrefix.onclick=async function(){const prefix=prompt('输入名称前缀（例如 teto）；留空清除',entryInfo(value).prefix);if(prefix===null)return;try{const result=await api('/api/prefix',{items:[{index:index,value:value}],prefix:prefix});await load();statusEl.textContent=result.message;}catch(error){statusEl.textContent=error.message;}};
    card.append(heading,detail);
    const isRemote=entry.value.startsWith('http://')||entry.value.startsWith('https://');
    if(isRemote){
      // 远程订阅只显示可编辑输入框，避免原始地址文本与输入框重复显示。
      detail.textContent='';
      const editInput=document.createElement('input');editInput.type='url';editInput.value=entry.value;editInput.style.cssText='display:none;box-sizing:border-box;width:100%;padding:9px;background:#111;color:#fff;border:1px solid #343a46;border-radius:8px;margin-top:8px';
      const editSave=document.createElement('button');editSave.textContent='保存订阅';editSave.style.display='none';editSave.style.padding='9px 12px';
      const editActions=document.createElement('div');editActions.style.cssText='display:none;flex-wrap:wrap;gap:4px;margin-top:6px';
      detail.append(editInput);
      editActions.append(editSave,editPrefix,button);
      detail.append(editActions);
      title.onclick=function(){
        const open=detail.style.display!=='block';
        detail.style.display=open?'block':'none';
        editInput.style.display=open?'block':'none';
        editActions.style.display=open?'flex':'none';
        editSave.style.display=open?'inline-block':'none';
      };
      editSave.onclick=async function(){this.disabled=true;try{const result=await api('/api/update-source',{index:index,value:value,url:editInput.value});await load();statusEl.textContent=result.message;}catch(error){statusEl.textContent=error.message;}finally{this.disabled=false;}};
      const trafficPanel=document.createElement('div');trafficPanel.style.cssText='margin-top:10px;padding:11px 10px;border-radius:12px;background:#f1eded;color:#756879;font-family:system-ui,sans-serif';
      const trafficTop=document.createElement('div');trafficTop.style.cssText='display:flex;align-items:center;gap:8px';
      const track=document.createElement('div');track.style.cssText='height:7px;flex:1;overflow:hidden;border-radius:999px;background:#d6ced1';
      const fill=document.createElement('div');fill.style.cssText='height:100%;width:0;border-radius:999px;background:linear-gradient(90deg,#57dfc6,#edb3df);transition:width .3s';track.appendChild(fill);
      const badge=document.createElement('div');badge.style.cssText='min-width:42px;padding:4px 7px;border-radius:999px;background:#f3c6dc;color:#a20e52;text-align:center;font-weight:700;font-size:12px';badge.textContent='—';badge.title='已用流量占比';trafficTop.appendChild(track);
      const bottom=document.createElement('div');bottom.style.cssText='display:flex;justify-content:space-between;gap:7px;flex-wrap:wrap;margin-top:11px;font-size:12px;line-height:1.4';
      const usage=document.createElement('span');usage.textContent='尚未查询流量';const badgeInline=document.createElement('span');badgeInline.textContent='—';badgeInline.style.cssText='padding:2px 6px;border-radius:999px;background:#f3c6dc;color:#a20e52;font-size:11px;font-weight:700';badgeInline.title='已用流量占比';const usageRow=document.createElement('span');usageRow.style.cssText='display:flex;align-items:center;gap:6px';usageRow.append(usage,badgeInline);const expiry=document.createElement('span');expiry.textContent='到期时间：—';bottom.append(usageRow,expiry);trafficPanel.append(trafficTop,bottom);
      const trafficMessage=document.createElement('div');trafficMessage.className='hint';trafficMessage.style.cssText='margin-top:8px;white-space:pre-wrap;font-size:12px;line-height:1.6';
      function renderTraffic(d){
        if(!d.provided){trafficMessage.textContent=d.message||'暂无缓存流量，请点击查询';return;}
        if(d.total===null||d.used===null||d.total<=0){trafficMessage.textContent='上游流量数据不完整';return;}
        const pct=Math.max(0,Math.min(100,d.used/d.total*100));fill.style.width=pct.toFixed(1)+'%';badge.textContent=pct.toFixed(1)+'%';badgeInline.textContent=pct.toFixed(1)+'%';
        usage.textContent=formatBytes(d.used)+' / '+formatBytes(d.total);expiry.textContent='到期时间：'+(d.expire?new Date(d.expire*1000).toLocaleString():'上游未提供明确时间');
        trafficMessage.textContent='剩余 '+formatBytes(d.remaining)+' · 查询时间 '+new Date(d.checkedAt).toLocaleString();
      }
      trafficPanel.style.cursor='pointer';
      trafficPanel.title='点击查询或刷新流量';
      let querying=false;
      async function queryTraffic(){if(querying)return;querying=true;trafficMessage.textContent='正在依次尝试候选 UA…';try{renderTraffic(await api('/api/traffic',{index:index,value:value}));}catch(error){trafficMessage.textContent=error.message;}finally{querying=false;}}
      trafficPanel.onclick=queryTraffic;
      api('/api/traffic',{index:index,value:value,cached:true}).then(d=>{if(d.cached)renderTraffic(d);}).catch(()=>{});
      card.append(trafficPanel,trafficMessage);
      const tlsBox=document.createElement('div');
      const tlsLabel=document.createElement('span');tlsLabel.textContent='此来源 VMess TLS证书：';
      const tlsSelect=document.createElement('select');tlsSelect.style.cssText='box-sizing:border-box;width:100%;max-width:100%;padding:10px;margin:8px 0;background:#222;color:white;border-radius:8px';
      for(const pair of [['inherit','保留上游设置（默认）'],['skip','跳过校验（降低安全性）'],['verify','强制校验证书']]){const option=document.createElement('option');option.value=pair[0];option.textContent=pair[1];tlsSelect.appendChild(option);}
      tlsSelect.value=entry.vmessTLS||'inherit';
      const tlsSave=document.createElement('button');tlsSave.textContent='保存证书';
      tlsSave.onclick=async function(){if(tlsSelect.value==='skip'&&!confirm('仅此来源的TLS VMess节点将跳过证书验证，会降低安全性。确认与服务商原配置一致？'))return;this.disabled=true;try{const data=await api('/api/source-vmess-tls',{index:index,value:value,mode:tlsSelect.value});await load();statusEl.textContent=data.message;}catch(error){statusEl.textContent=error.message;}finally{this.disabled=false;}};
      tlsBox.className='tls-box';tlsBox.append(tlsLabel,tlsSelect,tlsSave);tlsBox.style.cssText='display:flex;flex-direction:row;align-items:center;flex-wrap:wrap;width:100%;box-sizing:border-box;gap:8px;margin-top:10px';tlsLabel.style.flex='0 0 100%';tlsSave.style.marginTop='0';card.appendChild(tlsBox);
      const logPanel=document.createElement('pre');logPanel.className='node';logPanel.style.whiteSpace='pre-wrap';
      async function showSourceLog(refresh){
        logPanel.style.display='block';logPanel.textContent=refresh?'正在拉取并检测…':'正在读取最近一次日志…';
        try{
          const data=await api('/api/source-log',{index:index,value:value,refresh:refresh});
          const log=data.log;
          if(!log){logPanel.textContent='暂无日志。部署后更新一次聚合订阅，或点击“立即检测”。';return;}
          const lines=[
            '时间：'+new Date(log.time).toLocaleString(),
            '结果：'+(log.error?'失败 / 无有效节点':log.skipped?'成功，但有条目被跳过':'成功'),
            '耗时：'+log.ms+' ms',
            'HTTP：'+(log.http===null?'未取得响应':log.http),
            '格式：'+log.format,
            '重定向：'+(log.redirected?'是':'否'),
            '使用UA：'+log.ua,
            '提取：'+log.extracted+'；转换成功：'+log.converted+'；跳过：'+log.skipped,
            '成功协议：'+JSON.stringify(log.protocols)
          ];
          if(log.vmessTLS)lines.push('VMess证书设置：'+log.vmessTLS);
          if(log.uaSelection)lines.push('UA选择：'+log.uaSelection+'；最终采用：'+log.selectedUA);
          for(const a of log.uaAttempts||[])lines.push('UA候选 '+a.ua+'：提取 '+a.extracted+'；转换成功 '+a.converted+'；跳过 '+a.skipped+(a.error?'；'+a.error:''));
          if(log.trafficCheck)lines.push('流量查询：'+JSON.stringify(log.trafficCheck));
          if(log.detectedProtocols)lines.push('检测到的链接协议：'+JSON.stringify(log.detectedProtocols));
          if(log.error)lines.push('失败原因：'+log.error);
          for(const warning of log.warnings||[])lines.push('提示：'+warning);
          logPanel.textContent=lines.join('\\n');
        }catch(error){logPanel.textContent=error.message;}
      }
      const viewLog=document.createElement('button');viewLog.textContent='查看日志';
      viewLog.onclick=async function(){this.disabled=true;try{await showSourceLog(false);}finally{this.disabled=false;}};
      const testSource=document.createElement('button');testSource.textContent='立即检测';
      testSource.onclick=async function(){this.disabled=true;try{await showSourceLog(true);}finally{this.disabled=false;}};
      card.append(viewLog,testSource,logPanel);


    } else {
      const actions=document.createElement('div');actions.style.cssText='display:flex;flex-wrap:wrap;gap:4px;margin-top:6px';
      actions.append(editPrefix,button);card.appendChild(actions);
    }
    box.appendChild(card);
  });
  updateSelection();
}
document.getElementById('selectAll').onchange=function(){
  selectedItems.clear();
  if(this.checked)currentItems.forEach(function(_,index){selectedItems.add(index);});
  document.querySelectorAll('.item-check').forEach(function(box){box.checked=selectedItems.has(Number(box.dataset.index));});
  updateSelection();
};
document.getElementById('setPrefix').onclick=async function(){
  if(!selectedItems.size){statusEl.textContent='请先勾选条目';return;}
  const prefix=document.getElementById('batchPrefix').value;
  if(!confirm('确定为选中的 '+selectedItems.size+' 个条目'+(prefix?'设置前缀？':'清除前缀？')))return;
  this.disabled=true;
  try{const items=Array.from(selectedItems).map(function(index){return {index:index,value:currentItems[index]};});const result=await api('/api/prefix',{items:items,prefix:prefix});await load();statusEl.textContent=result.message;}catch(error){statusEl.textContent=error.message;}finally{this.disabled=false;}
};
document.getElementById('deleteSelected').onclick=async function(){
  if(!selectedItems.size)return;
  if(!confirm('确定批量删除选中的 '+selectedItems.size+' 个条目？此操作不可撤销。'))return;
  this.disabled=true;
  try{
    const items=Array.from(selectedItems).map(function(index){return {index:index,value:currentItems[index]};});
    const data=await api('/api/delete-batch',{items:items});
    await load();statusEl.textContent=data.message;
  }catch(error){statusEl.textContent=error.message;}
  finally{updateSelection();}
};
document.getElementById('add').onclick=async function(){const button=this;button.disabled=true;try{const data=await api('/api/add',{link:document.getElementById('links').value,prefix:document.getElementById('prefix').value});statusEl.textContent=data.message||'处理完成';if(data.ok){document.getElementById('links').value='';await load();}}catch(error){statusEl.textContent=error.message;}finally{button.disabled=false;}};
document.getElementById('refresh').onclick=function(){load().catch(error=>statusEl.textContent=error.message);};
load().catch(error=>statusEl.textContent=error.message);
</script></body></html>`;
}

const MOBILE_LIST_KEY = 'mobile:sources:v1';
const MOBILE_SNAPSHOT_PREFIX = 'mobile:snapshot:';
async function readMobileSources(env) {
  const data=JSON.parse(await env.SUB_DB.get(MOBILE_LIST_KEY)||'[]');
  if(!Array.isArray(data))throw new Error('Invalid mobile list');
  return data;
}
function mobileID(value){return typeof value==='string'&&/^[a-f0-9-]{36}$/.test(value);}
function mobileSourceInput(body){
  const address=String(body.url||'').trim();
  const target=new URL(address);
  if(!['https:','http:'].includes(target.protocol)||target.username||target.password||address.length>8192)throw new Error('Invalid source');
  return {url:address,prefix:normalizePrefix(body.prefix),filterMatch:String(body.filterMatch||""),filterExclude:String(body.filterExclude||"")};
}
function parseMobileSnapshot(raw){
  const parsed=parsePastedNodes(raw);
  let items=parsed.nodes;
  let invalid=parsed.invalid||0;
  if(parsed.error)throw new Error(parsed.error);
  if(!parsed.recognized){
    const decoded=safeBase64Decode(String(raw).trim());
    const config=parsePastedNodes(decoded);
    if(config.error)throw new Error(config.error);
    if(config.recognized){items=config.nodes;invalid+=config.invalid||0;}
    else items=extractLinks(raw);
  }
  const converted=convertNodes(items);
  invalid+=converted.skipped;
  if(!converted.proxies.length)throw new Error('未解析到有效节点，上次成功快照未修改');
  return {nodes:converted.proxies,skipped:invalid};
}
async function latestMobileSnapshot(env,id){const text=await env.SUB_DB.get(MOBILE_SNAPSHOT_PREFIX+id);return text?JSON.parse(text):null;}
async function mobileAPI(request,env,url){
  const path=url.pathname;
  const sources=await readMobileSources(env);
  if(path==='/api/mobile/summary'&&request.method==='GET'){const report=await env.SUB_DB.get('traffic:aggregate-report:v1');return json({ok:true,report:report?JSON.parse(report):null});}
  if(path==='/api/mobile/list'&&request.method==='GET'){
    const list=[];
    for(const source of sources){
      const snapshot=await latestMobileSnapshot(env,source.id);
      list.push({...source,uploadedAt:snapshot?snapshot.uploadedAt:null,nodeCount:snapshot?snapshot.nodes.length:0,skipped:snapshot?snapshot.skipped:0,traffic:snapshot?snapshot.traffic:null,trafficUpdatedAt:snapshot?snapshot.trafficUpdatedAt||snapshot.uploadedAt:null,trafficCarriedForward:snapshot?!!snapshot.trafficCarriedForward:false,trafficOrigin:snapshot?snapshot.trafficOrigin||"旧快照":"未上传",trafficIncluded:!!snapshot&&completeTraffic(snapshot.traffic)});
    }
    return json({ok:true,sources:list});
  }
  if(request.method!=='POST')return json({ok:false,message:'Method Not Allowed'},405);
  const body=await request.json();
  if(path==='/api/mobile/update'){
    const source=sources.find(s=>s.id===body.id);if(!source)return json({ok:false,message:'来源不存在'},404);
    let updated;try{updated=mobileSourceInput(body);}catch(_){return json({ok:false,message:'地址或前缀无效'},400);}
    if(updated.url!==source.url){
      const duplicate=sources.some(s=>s.id!==source.id&&s.url===updated.url&&s.prefix===updated.prefix);
      if(duplicate)return json({ok:false,message:'相同地址和前缀的来源已存在'},409);
      source.url=updated.url;
      // URL 变化时移除旧快照，避免新地址短暂显示旧节点；旧数据按 TTL 清理。
      await env.SUB_DB.delete(MOBILE_SNAPSHOT_PREFIX + source.id);
    }
    source.prefix=updated.prefix;source.filterMatch=updated.filterMatch;source.filterExclude=updated.filterExclude;await env.SUB_DB.put(MOBILE_LIST_KEY,JSON.stringify(sources));return json({ok:true,message:'订阅设置已保存'});
  }
  if(path==='/api/mobile/add'){
    let data;try{data=mobileSourceInput(body);}catch(_){return json({ok:false,message:'请输入有效HTTP/HTTPS订阅地址与前缀'},400);}
    if(data.url.startsWith(url.origin+SUB_PATH))return json({ok:false,message:'不能把聚合订阅本身添加为手机来源'},400);
    if(sources.length>=100)return json({ok:false,message:'最多100个手机来源'},400);
    if(sources.some(s=>s.url===data.url&&s.prefix===data.prefix))return json({ok:false,message:'此来源已存在'},409);
    const source={id:crypto.randomUUID(),...data,createdAt:Date.now()};
    sources.push(source);await env.SUB_DB.put(MOBILE_LIST_KEY,JSON.stringify(sources));
    return json({ok:true,source,message:'已保存手机来源，尚未上传节点'});
  }
  if(!mobileID(body.id))return json({ok:false,message:'来源ID无效'},400);
  const source=sources.find(s=>s.id===body.id);
  if(!source)return json({ok:false,message:'来源不存在，请刷新'},404);
  if(path==='/api/mobile/delete'){
    await env.SUB_DB.put(MOBILE_LIST_KEY,JSON.stringify(sources.filter(s=>s.id!==body.id)));
    // Unreferenced snapshot expires naturally; old cached list readers remain safe.
    return json({ok:true,message:'手机来源已移除，不再参与聚合'});
  }

  if(path==='/api/mobile/upload'){
    if(body.sourceURL!==source.url)return json({ok:false,message:'来源已变化，请刷新后重试'},409);
    const text=String(body.content||'');
    if(!text.trim()||text.length>2000000)return json({ok:false,message:'订阅内容为空或超过200万字符'},400);
    let result;try{result=parseMobileSnapshot(text);}catch(error){return json({ok:false,message:error.message||'解析失败，上次成功快照未修改'},400);}
    const header=String(body.userinfo||'').slice(0,4096);
    const received=header?parseSubscriptionTraffic(header):null;
    const previous=await latestMobileSnapshot(env,source.id);
    const fresh=completeTraffic(received);
    const traffic=fresh?received:previous&&completeTraffic(previous.traffic)?previous.traffic:received;
    const trafficUpdatedAt=fresh?Date.now():previous&&(previous.trafficUpdatedAt||previous.uploadedAt)||null;
    const trafficCarriedForward=!fresh&&completeTraffic(traffic);
    const snapshot={version:2,uploadedAt:Date.now(),method:body.method==='browser'?'手机浏览器拉取':'手动导入',nodes:result.nodes,skipped:result.skipped,traffic,trafficUpdatedAt,trafficCarriedForward,trafficOrigin:fresh?"上游响应头":previous&&previous.trafficOrigin||"未提供"};
    await env.SUB_DB.put(MOBILE_SNAPSHOT_PREFIX+source.id,JSON.stringify(snapshot),{expirationTtl:31536000});

    return json({ok:true,nodeCount:result.nodes.length,skipped:result.skipped,uploadedAt:snapshot.uploadedAt,traffic:snapshot.traffic,trafficUpdatedAt,trafficCarriedForward,message:'已上传 '+result.nodes.length+' 个节点，跳过 '+result.skipped+' 个；已替换该来源快照'});
  }
  return json({ok:false,message:'404'},404);
}

function mobileHtml(){return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>手机拉取与上传</title><style>body{margin:0;padding:18px;max-width:1000px;margin-inline:auto;background:#0f1115;color:#fff;font:14px system-ui,sans-serif;line-height:1.6}a{color:#70dcc7}input,textarea{box-sizing:border-box;width:100%;padding:10px;border:1px solid #343a46;border-radius:10px;background:#111;color:#fff;margin:6px 0}input[type=checkbox]{width:auto}button{padding:10px 14px;background:#00a74c;border:0;border-radius:10px;color:white;cursor:pointer;margin:6px 6px 6px 0}button:disabled{opacity:.5}.card{padding:14px;background:#1b1f27;border-radius:14px;margin:14px 0}.hint{color:#b4bdca}.address{word-break:break-all}.status,#status{white-space:pre-wrap;color:#9be7b3}summary{cursor:pointer}details{margin:10px 0}h3{margin:4px 0}.actions{display:flex;flex-wrap:wrap}.heading{display:flex;align-items:flex-start;gap:8px}.name{font-weight:bold;cursor:pointer;word-break:break-all;flex:1}.node{background:#111;border-radius:10px;padding:12px;margin-top:12px}.node[hidden]{display:none}.traffic{margin-top:10px;padding:11px 10px;border-radius:12px;background:#f1eded;color:#756879;cursor:pointer}.traffic[aria-busy=true]{opacity:.65}.track{height:7px;overflow:hidden;border-radius:999px;background:#d6ced1}.fill{height:100%;width:0;border-radius:999px;background:linear-gradient(90deg,#57dfc6,#edb3df)}.traffic-bottom{display:flex;justify-content:space-between;gap:7px;flex-wrap:wrap;margin-top:11px;font-size:12px;line-height:1.4}.usage{display:flex;align-items:center;gap:6px}.percent{padding:2px 6px;border-radius:999px;background:#f3c6dc;color:#a20e52;font-size:11px;font-weight:700}.hint,.status{font-size:12px;line-height:1.6}.card{margin-top:14px}.actions{gap:4px}</style></head><body><nav><a href=\"/\">CF直接拉取</a> · <strong>手机拉取与上传</strong></nav><h2>手机拉取与上传</h2><form id=\"addForm\" class=\"card\"><label>订阅地址</label><input id=\"url\" type=\"url\" required placeholder=\"https://…\"><label>节点名称前缀（可选）</label><input id=\"prefix\" maxlength=\"100\" placeholder=\"例如 teto → teto：香港节点\"><button>添加订阅</button></form><button id=\"updateAll\">手机更新全部</button><button id=\"refresh\">刷新快照列表</button><p id=\"aggregateReport\" class=\"hint\" style=\"white-space:pre-wrap\"></p><span id=\"selected\">已选 0 个</span><button id=\"deleteSelected\">批量删除</button><p id=\"status\" role=\"status\"></p><div id=\"list\"></div><script>const statusEl=document.getElementById('status');\nlet busy=false;\nasync function api(path,body){const res=await fetch(path,body===undefined?{credentials:'same-origin',cache:'no-store'}:{method:'POST',credentials:'same-origin',headers:{'content-type':'application/json'},body:JSON.stringify(body)});if(res.status===401){location.href='/login';throw new Error('请重新登录');}let d;try{d=await res.json();}catch(_){throw new Error('接口响应异常');}if(!res.ok||!d.ok)throw new Error(d.message||'请求失败');return d;}\nfunction element(tag,text,parent){const e=document.createElement(tag);if(text!==undefined)e.textContent=text;if(parent)parent.appendChild(e);return e;}\nfunction button(text,parent,fn){const b=element('button',text,parent);b.type='button';b.onclick=fn;return b;}\nasync function upload(source,content,userinfo,method){return api('/api/mobile/upload',{id:source.id,sourceURL:source.url,content,userinfo,method});}\nasync function localFetch(source){\n  const target=new URL(source.url);\n  if(target.protocol!=='https:')throw new Error('手机HTTPS页面通常无法拉取HTTP订阅，请用浏览器下载后导入文件。');\n  const controller=new AbortController();const timer=setTimeout(()=>controller.abort(),20000);\n  try{\n    // This request runs in the phone browser, never in the Worker. No proxy fallback.\n    const res=await fetch(source.url,{method:'GET',mode:'cors',credentials:'omit',cache:'no-store',referrerPolicy:'no-referrer',signal:controller.signal});\n    if(!res.ok)throw new Error('上游HTTP '+res.status);\n    const content=await res.text();\n    if(content.length>2000000)throw new Error('订阅超过200万字符');\n    const userinfo=res.headers.get('subscription-userinfo')||'';\n    const d=await upload(source,content,userinfo,'browser');\n    if(!userinfo)d.message+=d.trafficCarriedForward?'。未读到新流量头，沿用之前流量，请注意时间。':'。未读到流量头（可能未通过CORS暴露），流量暂不计入合计。';\n    return d;\n  }catch(error){if(error.name==='AbortError')throw new Error('手机拉取超时；上次CF快照保留。');if(error instanceof TypeError)throw new Error('浏览器无法读取上游：可能是CORS、网络、证书或浏览器拦截。不会改由CF拉取；请下载订阅文件后导入。');throw error;}finally{clearTimeout(timer);}\n}\nfunction sourceLabel(source){try{return (source.prefix?source.prefix+'：':'')+new URL(source.url).hostname;}catch(_){return '手机订阅';}}\nfunction bytes(n){if(n===null||n===undefined)return '—';if(!n)return '0 B';const units=['B','KiB','MiB','GiB','TiB'];const i=Math.max(0,Math.min(4,Math.floor(Math.log(n)/Math.log(1024))));return (n/1024**i).toFixed(2)+' '+units[i];}\nconst selected=new Set();\nfunction updateSelection(){document.getElementById('selected').textContent='已选 '+selected.size+' 个';}\nfunction sourceCard(source,parent){\n const card=element('section',undefined,parent);card.className='card';\n const heading=element('div',undefined,card);heading.className='heading';\n const check=element('input',undefined,heading);check.type='checkbox';check.style.cssText='width:auto;margin:3px 0 0;flex:0 0 auto';check.onchange=()=>{if(check.checked)selected.add(source.id);else selected.delete(source.id);updateSelection();};\n const title=element('div',sourceLabel(source),heading);title.className='name';title.tabIndex=0;title.setAttribute('role','button');title.setAttribute('aria-expanded','false');\n const detail=element('div',undefined,card);detail.className='node';detail.hidden=true;\n const address=element('input',undefined,detail);address.type='url';address.value=source.url;address.setAttribute('aria-label','订阅地址');\n const actions=element('div',undefined,detail);actions.className='actions';\n button('保存订阅',actions,async function(){this.disabled=true;try{const d=await api('/api/mobile/update',{id:source.id,url:address.value,prefix:source.prefix||''});statusEl.textContent=d.message;await load();}catch(e){msg.textContent=e.message;}finally{this.disabled=false;}});\n button('设置前缀',actions,async function(){const prefix=prompt('节点名称前缀，留空清除',source.prefix||'');if(prefix===null)return;try{const d=await api('/api/mobile/update',{id:source.id,url:source.url,prefix});statusEl.textContent=d.message;await load();}catch(e){msg.textContent=e.message;}});\n button('删除',actions,async function(){if(!confirm('从聚合中删除这个手机来源？'))return;try{await api('/api/mobile/delete',{id:source.id});await load();}catch(e){msg.textContent=e.message;}});\n function toggle(){detail.hidden=!detail.hidden;title.setAttribute('aria-expanded',String(!detail.hidden));}\n title.onclick=toggle;title.onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();toggle();}};\n const traffic=element('div',undefined,card);traffic.className='traffic';traffic.tabIndex=0;traffic.setAttribute('role','button');traffic.title='点击通过手机重新拉取并上传';\n const track=element('div',undefined,traffic);track.className='track';const fill=element('div',undefined,track);fill.className='fill';\n const bottom=element('div',undefined,traffic);bottom.className='traffic-bottom';\n const left=element('span',undefined,bottom);left.className='usage';const used=element('span','尚未取得流量',left);const pct=element('span','—',left);pct.className='percent';\n const expiry=element('span','到期时间：未提供',bottom);\n const info=element('p','',card);info.className='hint';\n const msg=element('p','',card);msg.className='status';\n function paint(data){const t=data.traffic;if(t&&t.total>0&&t.used!==null){const percent=Math.min(100,Math.max(0,t.used/t.total*100));fill.style.width=percent.toFixed(1)+'%';pct.textContent=percent.toFixed(1)+'%';used.textContent=bytes(t.used)+' / '+bytes(t.total);expiry.textContent='到期时间：'+(t.expire?new Date(t.expire*1000).toLocaleString():'上游未提供明确时间');}else{fill.style.width='0';pct.textContent='—';used.textContent='上游未提供可读取的完整流量信息';expiry.textContent='到期时间：未提供';}info.textContent=data.uploadedAt?'CF快照：'+data.nodeCount+' 个节点 · 更新于 '+new Date(data.uploadedAt).toLocaleString():'尚未上传快照，点击卡片拉取；失败可导入文件';if(data.trafficUpdatedAt)info.textContent+=' · 流量时间 '+new Date(data.trafficUpdatedAt).toLocaleString()+(data.trafficCarriedForward?'（沿用旧值）':'');}\n paint(source);\n async function refreshSource(){if(busy)return;busy=true;traffic.setAttribute('aria-busy','true');msg.textContent='正在通过手机网络拉取并上传…';try{const d=await localFetch(source);msg.textContent=d.message;paint(d);}catch(e){msg.textContent=e.message;}finally{busy=false;traffic.setAttribute('aria-busy','false');}}\n traffic.onclick=refreshSource;traffic.onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();refreshSource();}};\n const included=element('p',source.trafficIncluded?'流量数据：可计入汇总':'流量数据不完整：尚不能计入汇总',card);included.className='hint';\n const manual=element('details',undefined,detail);element('summary','导入订阅文件 / 粘贴内容',manual);\n const file=element('input',undefined,manual);file.type='file';file.accept='.txt,.yaml,.yml,.json,.conf,text/plain,application/json';\n const content=element('textarea',undefined,manual);content.placeholder='YAML / JSON / Base64 / 分享链接';content.style.height='110px';\n file.onchange=async()=>{try{if(file.files[0]){if(file.files[0].size>8000000)throw new Error('文件过大');content.value=await file.files[0].text();}}catch(e){msg.textContent=e.message;}};\n const userinfo=element('input',undefined,manual);userinfo.placeholder='可选：subscription-userinfo 响应头值';\n button('仅保存流量信息',manual,async function(){this.disabled=true;try{const d=await api('/api/mobile/traffic',{id:source.id,userinfo:userinfo.value});statusEl.textContent=d.message;await load();}catch(e){msg.textContent=e.message;}finally{this.disabled=false;}});\n\n button('上传内容',manual,async function(){this.disabled=true;try{const d=await upload(source,content.value,userinfo.value,'manual');paint(d);msg.textContent=d.message;}catch(e){msg.textContent=e.message;}finally{this.disabled=false;}});\n}\nasync function load(){const d=await api('/api/mobile/list');selected.clear();updateSelection();const box=document.getElementById('list');box.replaceChildren();for(const s of d.sources)sourceCard(s,box);if(!d.sources.length)element('p','暂无手机订阅，请先添加。',box);return d.sources;}\ndocument.getElementById('addForm').onsubmit=async function(e){e.preventDefault();const b=this.querySelector('button');b.disabled=true;try{const d=await api('/api/mobile/add',{url:document.getElementById('url').value,prefix:document.getElementById('prefix').value});this.reset();statusEl.textContent=d.message;await load();}catch(e){statusEl.textContent=e.message;}finally{b.disabled=false;}};\ndocument.getElementById('refresh').onclick=()=>load().catch(e=>statusEl.textContent=e.message);\ndocument.getElementById('deleteSelected').onclick=async()=>{if(!selected.size)return;if(!confirm('删除所选 '+selected.size+' 个手机来源？'))return;const ids=[...selected];try{for(const id of ids)await api('/api/mobile/delete',{id});await load();}catch(e){statusEl.textContent=e.message;}};\nasync function updateAll(){if(busy)return;busy=true;statusEl.textContent='正在通过手机更新全部来源…';try{const sources=(await api('/api/mobile/list')).sources;let ok=0,failed=0;const errors=[];for(const source of sources){try{await localFetch(source);ok++;}catch(e){failed++;errors.push(sourceLabel(source)+'：'+e.message);}}statusEl.textContent='成功 '+ok+'，失败 '+failed+'；失败来源保留旧快照。'+String.fromCharCode(10)+errors.join(String.fromCharCode(10));await load();}catch(e){statusEl.textContent=e.message;}finally{busy=false;}}\ndocument.getElementById('updateAll').onclick=updateAll;\nload().catch(e=>statusEl.textContent=e.message);\n\napi('/api/mobile/summary').then(d=>{const el=document.getElementById('aggregateReport');if(!d.report){el.textContent='尚无汇总记录，请更新CF聚合订阅后刷新本页。';return;}const r=d.report;el.textContent='最近聚合：'+new Date(r.checkedAt).toLocaleString()+'；手机流量计入 '+r.mobileKnown+'/'+r.mobileCount+' 来源'+String.fromCharCode(10)+r.mobile.map(m=>m.label+'：'+m.reason).join(String.fromCharCode(10));}).catch(()=>{});\n</script></body></html>";}
// Validates an edit before performing any write. KV has no compare-and-swap:
// the second list read below detects many stale edits, but not simultaneous writes.
function prepareCfSourceEdit(nodes, body, origin) {
  const fail = (message, status = 400) => ({ error: message, status });
  if (!Number.isInteger(body.index) || body.index < 0 || body.index >= nodes.length || typeof body.value !== 'string' || nodes[body.index] !== body.value) {
    return fail('列表已变化，本次未保存；请刷新后重试', 409);
  }
  const previous = nodes[body.index];
  const entry = unpackEntry(previous);
  const next = typeof body.url === 'string' ? body.url.trim() : '';
  if (!next || next.length > 8192 || /[\u0000-\u0020\u007f]/.test(next)) return fail('订阅地址无效或过长');
  try {
    if (!/^https?:\/\//i.test(next)) return fail('订阅地址必须以 http:// 或 https:// 开头');
    const target = new URL(next);
    if (!target.hostname || target.username || target.password) return fail('订阅地址无效，不支持URL内嵌用户名密码');
    if (target.origin === origin && (target.pathname === SUB_PATH || target.pathname === LOCAL_PATH)) return fail('不能将自身聚合地址设为上游订阅');
  } catch (_) { return fail('订阅地址格式错误'); }
  let prefix = entry.prefix;
  const filterMatch = typeof body.filterMatch === "string" ? body.filterMatch : String(entry.filterMatch || "");
  const filterExclude = typeof body.filterExclude === "string" ? body.filterExclude : String(entry.filterExclude || "");
  if (filterMatch.length > 256 || filterExclude.length > 256) return fail("正则筛选最多256字符");
  try { if (filterMatch) new RegExp(filterMatch); if (filterExclude) new RegExp(filterExclude); } catch (_) { return fail("正则表达式无效"); }
  if (Object.prototype.hasOwnProperty.call(body, 'prefix')) {
    if (typeof body.prefix !== 'string') return fail('前缀必须是文本');
    try { prefix = normalizePrefix(body.prefix); } catch (_) { return fail('前缀无效：最多100字符且不能包含控制字符'); }
  }
  if (nodes.some((stored, i) => {
    if (i === body.index) return false;
    const other = unpackEntry(stored);
    return other.value === next && other.prefix === prefix;
  })) return fail('相同订阅地址和前缀已存在，本次未保存', 409);
  // Preserve all known and future per-source fields. Always keep a valid envelope.
  const replacement = next === entry.value && prefix === entry.prefix ? previous : JSON.stringify({
    ...entry, kind: 'mihomo-prefixed-entry-v1', value: next, prefix, filterMatch, filterExclude
  });
  const changed = replacement !== previous;
  const updated = nodes.slice();
  updated[body.index] = replacement;
  return { nodes: updated, stored: replacement, changed, addressChanged: next !== entry.value, prefix };
}

