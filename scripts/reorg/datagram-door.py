#!/usr/bin/env python3
"""What is true of every packet channel leaves :udp for the root module (the outside door of DatagramLink, alpha23).

  datagram-door.py            run from a clean checkout of a base that still has the channel types in :udp

1. `ChannelHolding.kt` is cut out of udp's UdpOpen.kt: the channel's ownership (OwnedChannel, ChannelBody, ChannelOn, OwnedOnePeer,
   OwnedAnyPeer, `Datagrams.close(how)`, holdingChannel), which `openUdp` and `openDatagrams` hold a channel by alike.
2. move-packages.py step dd.1 (datagram-door-packages.tsv) rewrites the package lines and the imports of the seven files and of everyone
   who names them, inside :udp.
3. The files go from udp/src/commonMain to src/commonMain of the root module (`git mv`); what :udp and the QUIC modules still use of them
   is public under @InternalSocketApi (a marker that exists; none is new).

A file with no `package` line (tools/docs-samples/.../InterfacesNeedNoOptIn.kt) loses its imports to the mover: restore it
(`git checkout HEAD -- <file>`) and change its two imports by hand. The migration rows are hop9.tsv (move-packages.py --public dd.1).
This script only repeats step 2 and 3; step 1 and the visibility edit were hand edits of the first run.
"""
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
FILES = ["DatagramChannel", "Datagram", "DatagramCapabilities", "LinkOwned", "CutDatagrams", "SocketGone", "ChannelHolding"]

env = dict(os.environ, PACKAGES_TSV=os.path.join(HERE, "datagram-door-packages.tsv"))
subprocess.check_call([sys.executable, os.path.join(HERE, "move-packages.py"), "dd.1"], cwd=ROOT, env=env)
dest = "src/commonMain/kotlin/com/ditchoom/transport/datagram"
os.makedirs(os.path.join(ROOT, dest), exist_ok=True)
for name in FILES:
    subprocess.check_call(["git", "mv", f"udp/src/commonMain/kotlin/com/ditchoom/transport/datagram/{name}.kt", f"{dest}/{name}.kt"], cwd=ROOT)
