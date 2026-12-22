/** The probe as a named module: it reads the library's jars as automatic modules, by their Automatic-Module-Name. */
module probe.app {
    requires com.ditchoom.transport;
    requires com.ditchoom.tcp;
    requires com.ditchoom.http.client;
    requires com.ditchoom.quic.quiche;
    requires com.ditchoom.io;
    requires com.ditchoom.outcome;
    requires com.ditchoom.address;
    requires kotlin.stdlib;
    requires kotlinx.coroutines.core;
    requires com.ditchoom.buffer;
    // buffer reads sun.misc.Unsafe; an automatic module cannot say so, and the main module's requires are the only roots on the module path.
    requires jdk.unsupported;
}
