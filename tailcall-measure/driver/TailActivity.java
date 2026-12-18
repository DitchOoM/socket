package drv;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

public class TailActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getIntent().getBooleanExtra("installProfile", false)) installProfile();
        new Thread(() -> {
            try {
                for (String l : Main.measure(getIntent().getStringExtra("shape"), 200_000, 3000)) Log.i("TAILCALL", l);
                Log.i("TAILCALL", "DONE");
            } catch (Throwable t) { Log.e("TAILCALL", "failed", t); }
        }, "loop").start();
    }

    /** What androidx.profileinstaller does at first start: put the APK's baseline profile where ART merges it. */
    private void installProfile() {
        try (InputStream in = getAssets().open("dexopt/baseline.prof");
             FileOutputStream out = new FileOutputStream(new File("/data/misc/profiles/cur/0/" + getPackageName() + "/primary.prof"))) {
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            Log.i("TAILCALL", "profile written");
        } catch (Throwable t) { Log.e("TAILCALL", "profile install failed", t); }
    }
}
