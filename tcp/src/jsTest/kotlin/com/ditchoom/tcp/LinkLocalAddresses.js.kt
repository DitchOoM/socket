@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.nodeModule

/** Those on which two bare Node sockets reach each other (macOS never answers on a VPN's `utun` nor on `awdl0`), asked in a Node of its own. */
internal actual fun linkLocalAddressesWithZones(): List<String> {
    if (!isNodeJs) return emptyList()
    val node = js("process.execPath").unsafeCast<String>()
    val options = js("({encoding: 'utf8', stdio: ['ignore', 'pipe', 'inherit']})")
    val answer = nodeModule("child_process").execFileSync(node, arrayOf("-e", BARE_PAIRS), options).unsafeCast<String>()
    return answer.lines().filter { it.isNotEmpty() }
}

/** Dials every address at once; the second that answers ends it, or 2 s without one. */
private const val BARE_PAIRS = """
const net = require('net'), all = require('os').networkInterfaces(), win = process.platform === 'win32';
let left = 0, found = 0;
const done = () => process.exit(0);
for (const name of Object.keys(all)) for (const a of all[name]) {
  if (!a.address.startsWith('fe80:')) continue;
  left++;
  const host = a.address + '%' + (win ? a.scopeid : name);
  const gone = () => { if (--left === 0) done(); };
  const server = net.createServer(() => {}).on('error', gone).listen(0, host, () => {
    net.connect({ host: host, port: server.address().port }).on('error', gone).on('connect', () => {
      require('fs').writeSync(1, a.address + '%' + name + '\n');
      if (++found === 2) done();
      gone();
    });
  });
}
if (left === 0) done();
setTimeout(done, 2000);
"""

internal actual fun interfaceIndex(name: String): Int = nodeInterfaces().first { it.name == name }.scope.toInt()
