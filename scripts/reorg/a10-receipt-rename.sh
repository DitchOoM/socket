#!/bin/sh
# DatagramReceiveResult is a deleted 4.x name (DeletedFourXNamesCheck); the io receive result is DatagramReceipt.
cd "$(git rev-parse --show-toplevel)" || exit 1
git grep -lw DatagramReceiveResult -- . ':!scripts' | xargs perl -pi -e 's/\bDatagramReceiveResult\b/DatagramReceipt/g'
