#!/usr/bin/env node
// Runs every plain request/response case of llhttp_vectors.py's JSON through the llhttp inside this Node (its HTTPParser binding,
// strict mode) and writes what it did, as the same trace our tables compare: messages (start line, fields, body) and whether it
// errored. Usage: node --expose-internals scripts/conformance/llhttp_crosscheck.js cases.json out.json
const fs = require('fs');
const { internalBinding } = require('internal/test/binding'); // needs node --expose-internals
const { HTTPParser, methods } = internalBinding('http_parser');
const cases = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
const out = [];
for (const c of cases) {
  if (c.kind !== 'request' && c.kind !== 'response') continue;
  const isReq = c.kind === 'request';
  const parser = new HTTPParser();
  parser.initialize(isReq ? HTTPParser.REQUEST : HTTPParser.RESPONSE, {});
  const messages = [];
  let cur = null;
  let extra = [];
  let extraUrl = '';
  parser[HTTPParser.kOnHeaders] = (h, u) => { extra = extra.concat(h); extraUrl += u; };
  parser[HTTPParser.kOnHeadersComplete] = (major, minor, headers, method, url, status) => {
    headers = extra.concat(headers || []);
    url = extraUrl + (url || '');
    extra = [];
    extraUrl = '';
    const fields = [];
    for (let i = 0; i < headers.length; i += 2) fields.push(headers[i].toLowerCase() + ': ' + headers[i + 1].trim());
    cur = { start: isReq ? `${methods[method]} ${url} ${minor}` : `${minor} ${status}`, fields, body: '' };
    messages.push(cur);
    return 0;
  };
  parser[HTTPParser.kOnBody] = (b) => { cur.body += b.toString('latin1'); };
  parser[HTTPParser.kOnMessageComplete] = () => {};
  const buf = Buffer.from(c.input, 'hex');
  let error = false;
  const r = parser.execute(buf);
  if (r instanceof Error) error = true;
  out.push({ file: c.file, number: c.number, messages, error });
}
fs.writeFileSync(process.argv[3], JSON.stringify(out));
console.log(out.length, 'cases run on llhttp', process.versions.llhttp, 'in node', process.version);
