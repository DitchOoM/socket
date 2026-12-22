# liburing (Jens Axboe)

- Upstream: https://github.com/axboe/liburing, tag `liburing-2.15` (version and SHA-256 pinned in `gradle/libs.versions.toml`; the root build downloads and builds `liburing.a`).
- Licence: dual LGPL-2.1 and MIT. Its README says "All software contained within this repo is dual licensed LGPL and MIT, see COPYING and LICENSE, except for a header coming from the kernel which is dual licensed GPL with a Linux-syscall-note exception and MIT". We use it under the MIT licence, reproduced below, so the LGPL does not apply to our artifacts.
- Where it is inside our artifacts: `liburing.a` is linked statically into the Linux klibs of `:io-loop` (`io-loop/src/nativeInterop/cinterop/UringRing.def`, `staticLibraries.linux = liburing.a`), and so into every Linux native binary of an application that uses them.
- Not run: the Linux klibs cannot be built on macOS (the liburing build needs Linux), so this entry rests on the build script and the `.def`, not on a klib listing.

## Licence text (the upstream `LICENSE` file)

    Copyright 2020 Jens Axboe

    Permission is hereby granted, free of charge, to any person obtaining a
    copy of this software and associated documentation files (the
    "Software"), to deal in the Software without restriction, including
    without limitation the rights to use, copy, modify, merge, publish,
    distribute, sublicense, and/or sell copies of the Software, and to
    permit persons to whom the Software is furnished to do so, subject to
    the following conditions:

    The above copyright notice and this permission notice shall be included
    in all copies or substantial portions of the Software.

    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS
    OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
    MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
    IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
    CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,
    TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE
    SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
