#!/usr/bin/env python3
"""Rewrites the loose host/port call sites of every connect and bind entry point to the typed Dial / BindTo / Origin / Url forms.

Usage: migrate-dial-bind.py <root> [more roots or files...]   (rewrites *.kt and *.md in place; prints what it left for a hand edit)

  connectTcp(host, port, ...)                -> connectTcp(Dial(host, port), ...)
  bindTcp(port, config, host, backlog, ...)  -> bindTcp(BindTo..., config, backlog = Backlog.AtMost(n), ...)
  connectUdp(rhost, rport, lhost, lport, ..) -> connectUdp(Dial(rhost, rport), from = BindTo..., ...)
  bindUdp(lhost, lport, ...)                 -> bindUdp(BindTo..., ...)
  bindUdpMulticast(port, family, ...)        -> bindUdpMulticast(Port(port), family, ...)
  connectQuic(engine, host, port, alpn, ..)  -> connectQuic(engine, Dial(host, port), alpn, ...)
  connectQuic(engine, QuicPeer.Named(h, p))  -> connectQuic(engine, Dial(h, p), ...)
  bindQuic(engine, port, alpn, tls, ..host=) -> bindQuic(engine, BindTo..., alpn, tls, ...)
  connectHttp3(engine, host, port, ...)      -> connectHttp3(engine, Origin.Https(host, port), ...)
  bindHttp3(engine, tls, port, host, ...)    -> bindHttp3(engine, tls, BindTo..., ...)
  connectWebTransport("https://...", ...)    -> connectWebTransport(Url.Https("https://..."), ...)
  TcpConnection.transport(host, port, cfg)   -> TcpConnection.transport(Dial(host, port), cfg)
"""
import os
import re
import sys

LEFT = []


def split_args(text):
    """Split the text between a call's parentheses into top-level arguments (name or None, value)."""
    args, depth, cur, i, n = [], 0, [], 0, len(text)
    while i < n:
        c = text[i]
        if c == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                j = n if j < 0 else j + 3
            else:
                j = i + 1
                while j < n and text[j] != '"':
                    j += 2 if text[j] == '\\' else 1
                j += 1
            cur.append(text[i:j]); i = j; continue
        if c == "'":
            j = i + 1
            while j < n and text[j] != "'":
                j += 2 if text[j] == '\\' else 1
            cur.append(text[i:j + 1]); i = j + 1; continue
        if c in '([{':
            depth += 1
        elif c in ')]}':
            depth -= 1
        if c == ',' and depth == 0:
            args.append(''.join(cur)); cur = []
        else:
            cur.append(c)
        i += 1
    last = ''.join(cur)
    if last.strip():
        args.append(last)
    out = []
    for a in args:
        s = a.strip()
        m = re.match(r'^([A-Za-z_]\w*)\s*=\s*(?!=)(.*)$', s, re.S)
        out.append((m.group(1), m.group(2).strip()) if m else (None, s))
    return out


def find_close(text, open_idx):
    depth, i, n = 0, open_idx, len(text)
    while i < n:
        c = text[i]
        if c == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                continue
            i += 1
            while i < n and text[i] != '"':
                i += 2 if text[i] == '\\' else 1
        elif c == "'":
            i += 1
            while i < n and text[i] != "'":
                i += 2 if text[i] == '\\' else 1
        elif c in '([{':
            depth += 1
        elif c in ')]}':
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def bind_to(host, port, imports, family=None):
    """BindTo for the old host (None = every address) and port (None or 0 = ephemeral)."""
    eph = port is None or port.strip() in ('0', 'port = 0')
    p = 'LocalPort.Ephemeral' if eph else port
    if not eph and re.fullmatch(r'\d+', port.strip()):
        p = f'Port({port.strip()})'
        imports.add('Port')
    if eph:
        imports.add('LocalPort')
    h = None if host is None else host.strip()
    if h in (None, 'null', 'ANY_ADDRESS', '"::"'):
        if eph:
            imports.add('BindTo')
            return 'BindTo.Ephemeral'
        imports.add('BindTo')
        return f'BindTo.anyAddress({p})'
    imports.add('BindTo')
    if h in ('"0.0.0.0"',):
        imports.add('Stack')
        return f'BindTo.anyAddress({p}, Stack.V4Only)'
    if h in ('"127.0.0.1"', '"localhost"'):
        return f'BindTo.loopback({p})'
    if h == '"::1"':
        imports.add('IpFamily')
        return f'BindTo.loopback({p}, IpFamily.V6)'
    imports.add('IpAddress')
    return f'BindTo.at(IpAddress({h}), {p})'


def named(args, params):
    """Map args to old parameter names (positional by order), keeping original text."""
    out, pos = {}, 0
    for nm, v in args:
        if nm is None:
            if pos < len(params):
                out[params[pos]] = v
            else:
                out['@trailing' + str(pos)] = v
            pos += 1
        else:
            out[nm] = v
    return out, pos


def render(parts):
    return ', '.join(parts)


def rewrite_call(fn, argtext, imports, path):
    args = split_args(argtext)
    if fn == 'connectTcp':
        m, pos = named(args, ['host', 'port', 'config', 'onThrow'])
        if 'host' not in m or 'port' not in m:
            return None
        imports.add('Dial')
        rest = remaining(args, {'host', 'port'}, 2)
        return render([f'Dial({m["host"]}, {m["port"]})'] + rest)
    if fn == 'transport':
        m, pos = named(args, ['host', 'port', 'config'])
        if 'host' not in m or 'port' not in m:
            return None
        imports.add('Dial')
        rest = remaining(args, {'host', 'port'}, 2)
        return render([f'Dial({m["host"]}, {m["port"]})'] + rest)
    if fn == 'bindTcp':
        m, pos = named(args, ['port', 'config', 'host', 'backlog', 'onThrow'])
        if 'port' not in m:
            return None
        parts = [bind_to(m.get('host'), m['port'], imports)]
        if 'config' in m:
            parts.append(m['config'] if find_pos(args, 'config', ['port', 'config', 'host', 'backlog', 'onThrow']) == 1 else f'config = {m["config"]}')
        if 'backlog' in m and m['backlog'].strip() != '0':
            imports.add('Backlog')
            parts.append(f'backlog = Backlog.AtMost({m["backlog"]})')
        if 'onThrow' in m:
            parts.append(f'onThrow = {m["onThrow"]}')
        parts += trailing(args, 5)
        return render(parts)
    if fn == 'connectUdp':
        order = ['remoteHost', 'remotePort', 'localHost', 'localPort', 'receiveBufferSize', 'config', 'onThrow']
        m, pos = named(args, order)
        if 'remoteHost' not in m or 'remotePort' not in m:
            return None
        imports.add('Dial')
        parts = [f'Dial({m["remoteHost"]}, {m["remotePort"]})']
        if 'localHost' in m or 'localPort' in m:
            parts.append('from = ' + bind_to(m.get('localHost'), m.get('localPort'), imports))
        for k in ('receiveBufferSize', 'config', 'onThrow'):
            if k in m:
                parts.append(f'{k} = {m[k]}')
        parts += trailing(args, 7)
        return render(parts)
    if fn == 'bindUdp':
        order = ['localHost', 'localPort', 'receiveBufferSize', 'config', 'onThrow']
        m, pos = named(args, order)
        parts = [bind_to(m.get('localHost'), m.get('localPort'), imports)]
        for k in ('receiveBufferSize', 'config', 'onThrow'):
            if k in m:
                parts.append(f'{k} = {m[k]}')
        parts += trailing(args, 5)
        return render(parts)
    if fn == 'bindUdpMulticast':
        order = ['port', 'family', 'receiveBufferSize', 'config', 'onThrow']
        m, pos = named(args, order)
        if 'port' not in m:
            return None
        p = m['port']
        if re.fullmatch(r'\d+', p.strip()):
            imports.add('Port')
            p = f'Port({p.strip()})'
        parts = [p]
        for k in ('family', 'receiveBufferSize', 'config', 'onThrow'):
            if k in m:
                parts.append(f'{k} = {m[k]}' if k != 'family' else m[k])
        parts += trailing(args, 5)
        return render(parts)
    if fn == 'connectQuic':
        if len(args) < 2:
            return None
        eng = args[0][1] if args[0][0] in (None, 'engine') else None
        if eng is None:
            return None
        second = args[1][1]
        m_named = re.match(r'^QuicPeer\.Named\((.*)\)$', second, re.S)
        if args[1][0] in (None, 'peer') and m_named:
            hp = split_args(m_named.group(1))
            if len(hp) == 2:
                imports.add('Dial')
                return render([eng, f'Dial({hp[0][1]}, {hp[1][1]})'] + [rebuild(a) for a in args[2:]])
        if args[1][0] in (None, 'peer') and (second.startswith('QuicPeer.') or second == 'peer' or 'Candidates' in second):
            LEFT.append((path, 'connectQuic with a QuicPeer: ' + second[:60]))
            return None
        if len(args) >= 4 and args[1][0] in (None, 'host') and args[2][0] in (None, 'port'):
            imports.add('Dial')
            return render([eng, f'Dial({args[1][1]}, {args[2][1]})'] + [rebuild(a) for a in args[3:]])
        return None
    if fn == 'bindQuic':
        order = ['engine', 'port', 'alpn', 'tls', 'options', 'host', 'config']
        m, pos = named(args, order)
        if 'port' not in m or 'engine' not in m:
            return None
        parts = [m['engine'], bind_to(m.get('host'), m['port'], imports)]
        for k in ('alpn', 'tls', 'options', 'config'):
            if k in m:
                parts.append(m[k] if find_pos(args, k, order) == len(parts) else f'{k} = {m[k]}')
        parts += trailing(args, 7)
        return render(parts)
    if fn == 'connectHttp3':
        order = ['engine', 'host', 'port']
        m, pos = named(args, order)
        if 'host' not in m or 'engine' not in m:
            return None
        imports.add('Origin')
        o = f'Origin.Https({m["host"]}, {m["port"]})' if 'port' in m else f'Origin.Https({m["host"]})'
        rest = remaining(args, {'engine', 'host', 'port'}, 3)
        return render([m['engine'], o] + rest)
    if fn == 'bindHttp3':
        order = ['engine', 'tls', 'port', 'host']
        m, pos = named(args, order)
        if 'engine' not in m:
            return None
        if 'tls' not in m and 'certificate' not in m:
            return None
        parts = [m['engine']]
        tls_key = 'tls' if 'tls' in m else 'certificate'
        parts.append(m[tls_key] if find_pos(args, tls_key, order) == 1 else f'{tls_key} = {m[tls_key]}')
        parts.append('at = ' + bind_to(m.get('host'), m.get('port'), imports))
        rest = remaining(args, {'engine', 'tls', 'certificate', 'port', 'host'}, 4)
        return render(parts + rest)
    if fn == 'connectWebTransport':
        if not args:
            return None
        nm, v = args[0]
        if nm not in (None, 'url'):
            return None
        if not v.startswith('"'):
            LEFT.append((path, 'connectWebTransport url expression: ' + v[:50]))
            return None
        imports.add('Url')
        return render([f'Url.Https({v})'] + [rebuild(a) for a in args[1:]])
    return None


def find_pos(args, key, order):
    pos = 0
    for nm, v in args:
        if nm is None:
            if pos < len(order) and order[pos] == key:
                return pos
            pos += 1
        elif nm == key:
            return -1
    return -2


def rebuild(a):
    return a[1] if a[0] is None else f'{a[0]} = {a[1]}'


def remaining(args, consumed, positional_count):
    """The arguments that are not consumed, in order; positional ones past the consumed prefix stay positional."""
    out, pos = [], 0
    for nm, v in args:
        if nm is None:
            pos += 1
            if pos <= positional_count:
                continue
            out.append(v)
        elif nm in consumed:
            continue
        else:
            out.append(f'{nm} = {v}')
    return out


def trailing(args, positional_count):
    out, pos = [], 0
    for nm, v in args:
        if nm is None:
            pos += 1
            if pos > positional_count:
                out.append(v)
    return out


FUNS = ['connectTcp', 'bindTcp', 'connectUdp', 'bindUdp', 'bindUdpMulticast', 'connectQuic', 'bindQuic', 'connectHttp3',
        'bindHttp3', 'connectWebTransport']
CALL = re.compile(r'(?<![\w])(' + '|'.join(FUNS) + r'|(?<=Connection\.)transport|(?<=Companion\.)transport)\s*\(')
DECL_PREFIX = re.compile(r'\bfun\s+(<[^>]*>\s*)?[\w.<>?, ]*$')
IMPORT_OF = {'Dial': 'com.ditchoom.address', 'BindTo': 'com.ditchoom.address', 'Port': 'com.ditchoom.address',
             'LocalPort': 'com.ditchoom.address', 'Backlog': 'com.ditchoom.address', 'IpAddress': 'com.ditchoom.address',
             'IpFamily': 'com.ditchoom.address', 'Stack': 'com.ditchoom.address', 'Origin': 'com.ditchoom.http',
             'Url': 'com.ditchoom.http'}


def rewrite_text(text, path):
    imports = set()
    out, i = [], 0
    while True:
        m = CALL.search(text, i)
        if not m:
            out.append(text[i:]); break
        start = m.start()
        line_start = text.rfind('\n', 0, start) + 1
        prefix = text[line_start:start]
        o = m.end() - 1
        if DECL_PREFIX.search(prefix):
            out.append(text[i:m.end()]); i = m.end(); continue
        c = find_close(text, o)
        if c < 0:
            out.append(text[i:m.end()]); i = m.end(); continue
        inner = text[o + 1:c]
        fn = m.group(1)
        try:
            new = rewrite_call(fn, inner, imports, path)
        except Exception as e:  # noqa
            LEFT.append((path, f'{fn}: {e}'))
            new = None
        if new is None or already_typed(fn, inner):
            out.append(text[i:o + 1]); i = o + 1; continue
        multiline = '\n' in inner
        out.append(text[i:o + 1])
        if multiline:
            ind = re.match(r'\s*\n(\s*)', inner)
            new = reindent(fn, inner, new, ind.group(1) if ind else '')
            out.append(new)
        else:
            out.append(new)
        i = c
    return ''.join(out), imports


def already_typed(fn, inner):
    """True when the call already passes a typed value where the old host/port went (the script is idempotent)."""
    head = ' '.join(a[1] for a in split_args(inner)[:3])
    return re.search(r'(?<![\w.])(Dial|BindTo|Origin|Url)\b[.(]|\bDial\.|\bBindTo\.|\bOrigin\.|\bUrl\.', head) is not None


def reindent(fn, inner, new, ind):
    if not ind:
        return new
    parts = split_top(new)
    trailing_comma = ',' if inner.rstrip().endswith(',') else ''
    return '\n' + ',\n'.join(ind + p.strip() for p in parts) + trailing_comma + '\n' + ind[:-4]


def split_top(s):
    out, depth, cur = [], 0, []
    for ch in s:
        if ch in '([{':
            depth += 1
        elif ch in ')]}':
            depth -= 1
        if ch == ',' and depth == 0:
            out.append(''.join(cur)); cur = []
        else:
            cur.append(ch)
    if ''.join(cur).strip():
        out.append(''.join(cur))
    return out


def add_imports(text, imports):
    if not imports:
        return text
    if not text.lstrip().startswith(('package', '@file', '/*', '//')) and 'package ' not in text[:2000]:
        return text  # markdown etc.
    existing = set(re.findall(r'^import\s+([\w.]+)', text, re.M))
    pkg = re.search(r'^package\s+([\w.]+)', text, re.M)
    need = []
    for name in sorted(imports):
        fq = f'{IMPORT_OF[name]}.{name}'
        if fq in existing or (pkg and pkg.group(1) == IMPORT_OF[name]):
            continue
        if re.search(r'^import\s+' + re.escape(IMPORT_OF[name]) + r'\.\*', text, re.M):
            continue
        need.append(f'import {fq}')
    if not need:
        return text
    m = list(re.finditer(r'^import .*$', text, re.M))
    if m:
        pos = m[-1].end()
        return text[:pos] + '\n' + '\n'.join(need) + text[pos:]
    p = re.search(r'^package .*$', text, re.M)
    if p:
        return text[:p.end()] + '\n\n' + '\n'.join(need) + text[p.end():]
    return text


def main(roots):
    changed = 0
    for root in roots:
        files = []
        if os.path.isfile(root):
            files = [root]
        else:
            for d, ds, fs in os.walk(root):
                ds[:] = [x for x in ds if x not in ('build', '.git', '.gradle', 'node_modules', 'out', 'api')]
                files += [os.path.join(d, f) for f in fs if f.endswith(('.kt', '.md', '.kts'))]
        for f in files:
            try:
                t = open(f, encoding='utf-8').read()
            except Exception:
                continue
            if not any(fn in t for fn in FUNS) and 'transport(' not in t:
                continue
            new, imports = rewrite_text(t, f)
            if new != t:
                new = add_imports(new, imports)
                open(f, 'w', encoding='utf-8').write(new)
                changed += 1
    print(f'changed {changed} files')
    for p, why in LEFT:
        print(f'LEFT {p}: {why}')


if __name__ == '__main__':
    main(sys.argv[1:] or ['.'])
