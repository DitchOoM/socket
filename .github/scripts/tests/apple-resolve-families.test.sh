#!/usr/bin/env bash
# nw_resolve (NWResolve.def) over a DNS-SD that answers when this test says: which answers end a lookup. IPv4 answers at once here and
# IPv6 only 200 ms later, or never, or with an error, which no real resolver does on demand. macOS only: the helper is Objective-C.
set -euo pipefail
[ "$(uname)" = Darwin ] || { echo "SKIP apple-resolve-families: needs macOS"; exit 0; }
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
interop="$root/src/nativeInterop/cinterop"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
sed '1,/^---$/d' "$interop/NWResolve.def" > "$work/helper.inc"
cat > "$work/main.m" <<'M'
#import "nw_resolve.h"
#include <dns_sd.h>
enum { Late, Never, Fails } sixes;
static DNSServiceErrorType fakeStart(DNSServiceRef *ref, DNSServiceFlags f, uint32_t i, DNSServiceProtocol p, const char *host,
    DNSServiceGetAddrInfoReply reply, void *context);
static void fakeSetQueue(DNSServiceRef ref, dispatch_queue_t queue);
static void fakeFree(DNSServiceRef ref) {}
#define DNSServiceGetAddrInfo fakeStart
#define DNSServiceSetDispatchQueue fakeSetQueue
#define DNSServiceRefDeallocate fakeFree
#include "helper.inc"
static DNSServiceGetAddrInfoReply replyTo; static void *contextOf; static int run;
static DNSServiceErrorType fakeStart(DNSServiceRef *ref, DNSServiceFlags f, uint32_t i, DNSServiceProtocol p, const char *host,
    DNSServiceGetAddrInfoReply reply, void *context) { *ref = (DNSServiceRef)1; replyTo = reply; contextOf = context; return 0; }
static void fakeSetQueue(DNSServiceRef ref, dispatch_queue_t queue) {
    dispatch_async(queue, ^{
        struct sockaddr_in v4 = { .sin_len = sizeof v4, .sin_family = AF_INET };
        inet_pton(AF_INET, "192.0.0.170", &v4.sin_addr);
        replyTo(ref, kDNSServiceFlagsAdd, 0, 0, "x", (struct sockaddr *)&v4, 1, contextOf);
    });
    if (sixes == Never) return;
    int mine = run;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 200 * NSEC_PER_MSEC), queue, ^{
        if (mine != run) return;
        struct sockaddr_in6 v6 = { .sin6_len = sizeof v6, .sin6_family = AF_INET6 };
        inet_pton(AF_INET6, "2001:db8::c000:aa", &v6.sin6_addr);
        replyTo(ref, kDNSServiceFlagsAdd, 0, sixes == Fails ? kDNSServiceErr_Refused : 0, "x", (struct sockaddr *)&v6, 1, contextOf);
    });
}
static int failures;
static void expect(const char *what, int six, int families, NSString *want) {
    sixes = six; run++;
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    __block NSString *got;
    NSArray *query = nw_helper_resolve_start("x.test", families, 1000, ^(NSArray<NSString *> *addresses, int32_t status, int32_t raw) {
        run++;
        got = [NSString stringWithFormat:@"%d %@", status, [addresses componentsJoinedByString:@","] ?: @"none"];
        dispatch_semaphore_signal(done);
    });
    dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
    nw_helper_resolve_cancel(query);
    if (![got isEqual:want]) { failures++; printf("FAIL %s: %s, expected %s\n", what, got.UTF8String, want.UTF8String); }
    else printf("ok %s\n", what);
}
int main(void) { @autoreleasepool {
    expect("a connect starts with the family that is there", Late, 0, @"0 192.0.0.170");
    expect("both families are waited for", Late, 1, @"0 192.0.0.170,2001:db8::c000:aa");
    expect("one family alone is timed out", Never, 1, @"2 none");
    expect("one family alone is that family's error", Fails, 1, @"3 none");
    return failures;
} }
M
clang -fobjc-arc -Wno-nullability-completeness -I "$interop" -framework Foundation "$work/main.m" -o "$work/run"
"$work/run"
echo "PASS apple-resolve-families"
