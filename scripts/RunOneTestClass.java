import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.io.PrintWriter;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Runs one test class on the JUnit Platform with the service-loaded listeners (the leak kit, the pool-out check) of its module. */
public final class RunOneTestClass {
    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request().selectors(selectClass(args[0])).build();
        Launcher launcher = LauncherFactory.create();
        var summary = new SummaryGeneratingListener();
        launcher.execute(request, summary);
        var out = new PrintWriter(System.out);
        summary.getSummary().printTo(out);
        summary.getSummary().printFailuresTo(out, 20);
        out.flush();
        if (summary.getSummary().getTotalFailureCount() > 0) System.exit(1);
    }
}
