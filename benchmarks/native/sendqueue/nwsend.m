// Prototype: what Network.framework keeps unsent for a TCP connection whose reader slows down.
//   nwsend <port> <secs> <early sends>   listens with nw_listener, accepts ONE connection, sends 64 KiB blocks keeping at most
//                                        <early sends> nw_connection_send calls unanswered (the library's EarlySendSink keeps 4);
//                                        every 250 ms prints the bytes the kernel holds (nw_tcp_get_available_send_buffer).
#import <Foundation/Foundation.h>
#import <Network/Network.h>
#include <stdatomic.h>

static atomic_long outstanding, sent, done_bytes;

int main(int c, char **v) {
  @autoreleasepool {
    int port = atoi(v[1]); double secs = atof(v[2]); long early = atol(v[3]);
    dispatch_queue_t q = dispatch_queue_create("nw", DISPATCH_QUEUE_SERIAL);
    nw_parameters_t p = nw_parameters_create_secure_tcp(NW_PARAMETERS_DISABLE_PROTOCOL, ^(nw_protocol_options_t o) { nw_tcp_options_set_no_delay(o, true); });
    char ps[16]; snprintf(ps, sizeof ps, "%d", port);
    nw_listener_t l = nw_listener_create_with_port(ps, p);
    static char block[65536];
    dispatch_data_t data = dispatch_data_create(block, sizeof block, q, DISPATCH_DATA_DESTRUCTOR_DEFAULT);
    __block nw_connection_t conn = nil;
    __block void (^pump)(void);
    pump = ^{
      while (atomic_load(&outstanding) < early) {
        atomic_fetch_add(&outstanding, 1);
        nw_connection_send(conn, data, NW_CONNECTION_DEFAULT_MESSAGE_CONTEXT, false, ^(nw_error_t e) {
          atomic_fetch_sub(&outstanding, 1);
          if (!e) { atomic_fetch_add(&done_bytes, 65536); pump(); }
        });
        atomic_fetch_add(&sent, 65536);
      }
    };
    nw_listener_set_new_connection_handler(l, ^(nw_connection_t n) {
      if (conn) { nw_connection_cancel(n); return; }
      conn = n; nw_connection_set_queue(n, q);
      nw_connection_set_state_changed_handler(n, ^(nw_connection_state_t s, nw_error_t e) { if (s == nw_connection_state_ready) pump(); });
      nw_connection_start(n);
    });
    nw_listener_set_queue(l, q); nw_listener_start(l);
    while (!conn) usleep(10000);
    double t0 = [NSDate timeIntervalSinceReferenceDate];
    while ([NSDate timeIntervalSinceReferenceDate] - t0 < secs) {
      usleep(250000);
      dispatch_sync(q, ^{
        nw_protocol_definition_t tcp = nw_protocol_copy_tcp_definition();
        nw_protocol_metadata_t m = nw_connection_copy_protocol_metadata(conn, tcp);
        printf("t=%.2f kernel_held_kb=%u completed_mb=%.1f handed_mb=%.1f\n", [NSDate timeIntervalSinceReferenceDate] - t0,
               m ? nw_tcp_get_available_send_buffer(m) / 1024 : 0, atomic_load(&done_bytes) / 1e6, atomic_load(&sent) / 1e6);
        fflush(stdout);
      });
    }
    nw_connection_force_cancel(conn);
    return 0;
  }
}
