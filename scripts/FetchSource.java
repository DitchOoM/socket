import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Fetches a third-party source a build needs. The one way a build of this repository does that:
 *
 *   java scripts/FetchSource.java archive <url> <sha256> <store folder>          prints the archive's path as its last line
 *   java scripts/FetchSource.java clone <url> <tag> <commit> <folder>            a shallow git clone with its submodules, at that commit
 *
 * An archive is kept in the store folder under its SHA-256 and asked for once: the next build takes it from there, after the same check.
 *
 * A tag can be moved, so a clone counts only at its expected commit, which names every byte of it and the commit of every submodule. A folder
 * that is there already is not cloned again, but held to the same commit.
 *
 * What a later try can cure is tried again after 5, 15, 45 and 90 seconds: a status of 5xx, 408 or 429, a connection that fails or breaks,
 * and no complete answer within two minutes. Everything else fails at once: any other status (a 404 is a wrong address) and an archive with
 * another SHA-256 or a clone at another commit, which is never kept.
 *
 * FETCH_PAUSES="1 1" replaces the pauses and FETCH_TIMEOUT_SECONDS the two minutes, for the tests.
 */
public final class FetchSource {
    private static final class Again extends Exception {
        Again(String why) { super(why); }
    }

    private static final class Never extends Exception {
        Never(String why) { super(why); }
    }

    private interface Try<T> {
        T run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        try {
            if (args.length == 4 && args[0].equals("archive")) {
                System.out.println(archive(URI.create(args[1]), args[2].toLowerCase(), Path.of(args[3])));
            } else if (args.length == 5 && args[0].equals("clone")) {
                cloned(args[1], args[2], args[3], Path.of(args[4]));
            } else {
                System.err.println("usage: FetchSource.java archive <url> <sha256> <store folder> | clone <url> <tag> <commit> <folder>");
                System.exit(2);
            }
        } catch (Never e) {
            System.err.println("fetch: " + e.getMessage());
            System.exit(1);
        }
    }

    private static Path archive(URI url, String sha256, Path store) throws Exception {
        Path kept = store.resolve(sha256 + ".tar.gz");
        if (Files.exists(kept)) {
            if (sha256(kept).equals(sha256)) {
                System.err.println("fetch: " + url + " is in the store");
                return kept;
            }
            System.err.println("fetch: the stored copy of " + url + " is damaged; asking again");
        }
        Files.createDirectories(store);
        return retried(url.toString(), () -> {
            Path part = Files.createTempFile(store, ".part-", ".tar.gz");
            try {
                download(url, part);
                String got = sha256(part);
                if (!got.equals(sha256)) throw new Never(url + " has SHA-256 " + got + ", expected " + sha256);
                // Another build may have put the same archive there meanwhile: the same bytes.
                Files.move(part, kept, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return kept;
            } finally {
                Files.deleteIfExists(part);
            }
        });
    }

    private static void download(URI url, Path to) throws Again, Never, InterruptedException {
        long seconds = Long.parseLong(System.getenv().getOrDefault("FETCH_TIMEOUT_SECONDS", "120"));
        HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(Math.min(seconds, 20)))
            .build();
        // The time covers the whole answer: a request's own timeout ends with its headers.
        var answer = client.sendAsync(HttpRequest.newBuilder(url).build(), HttpResponse.BodyHandlers.ofFile(to));
        try {
            int status = answer.get(seconds, TimeUnit.SECONDS).statusCode();
            if (status == 200) return;
            if (status >= 500 || status == 408 || status == 429) throw new Again("status " + status);
            throw new Never(url + " answered " + status);
        } catch (TimeoutException e) {
            answer.cancel(true);
            throw new Again("no complete answer within " + seconds + " s");
        } catch (ExecutionException e) {
            throw new Again(String.valueOf(e.getCause()));
        }
    }

    private static void cloned(String url, String tag, String commit, Path folder) throws Exception {
        if (Files.exists(folder)) {
            String at = commitOf(folder);
            if (!at.equals(commit)) throw new Never(folder + " is at " + at + ", expected " + commit + " (" + url + " " + tag + "); remove it to clone again");
            return;
        }
        Path part = folder.resolveSibling("." + folder.getFileName() + ".part");
        retried(url + " at " + tag, () -> {
            delete(part);
            // Read as text below, so not in the user's language.
            var git = new ProcessBuilder("git", "clone", "--recursive", "--depth", "1", "--branch", tag, url, part.toString())
                .redirectErrorStream(true);
            git.environment().put("LC_ALL", "C");
            git.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process process = git.start();
            List<String> said = new ArrayList<>();
            try (var lines = process.inputReader()) {
                for (String line; (line = lines.readLine()) != null; ) {
                    System.err.println(line);
                    said.add(line);
                }
            }
            if (process.waitFor() != 0) {
                String why = said.stream().filter(l -> l.startsWith("fatal:") || l.startsWith("error:")).reduce((a, b) -> b).orElse("git failed");
                if (said.stream().anyMatch(FetchSource::curable)) throw new Again(why);
                throw new Never(url + " at " + tag + ": " + why);
            }
            String at = commitOf(part);
            if (!at.equals(commit)) {
                delete(part);
                throw new Never(url + ": the tag " + tag + " names " + at + ", expected " + commit);
            }
            // The submodules' .git files hold paths relative to the clone, so the whole folder can be moved.
            Files.move(part, folder, StandardCopyOption.ATOMIC_MOVE);
            return folder;
        });
    }

    /** The commit checked out in [folder] itself: git would answer for a repository above it. */
    private static String commitOf(Path folder) throws Exception {
        var git = new ProcessBuilder("git", "--git-dir=" + folder.resolve(".git"), "rev-parse", "--verify", "HEAD^{commit}")
            .redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = git.start();
        String said = new String(process.getInputStream().readAllBytes()).trim();
        return process.waitFor() == 0 ? said : "no commit git can read";
    }

    /** What git says about a server that fails or a connection that breaks. A tag or a repository that is not there reads otherwise. */
    private static boolean curable(String line) {
        return line.matches(".*(returned error: (5\\d\\d|408|429)|[Cc]ould not resolve host|[Tt]imed out|Connection reset|Connection refused"
            + "|[Ff]ailed to connect|early EOF|unexpected disconnect|RPC failed|the remote end hung up).*");
    }

    private static <T> T retried(String what, Try<T> action) throws Exception {
        String[] pauses = System.getenv().getOrDefault("FETCH_PAUSES", "5 15 45 90").trim().split(" +");
        for (int i = 0; ; i++) {
            String why;
            try {
                return action.run();
            } catch (Again e) {
                why = e.getMessage();
            }
            if (i == pauses.length) throw new Never(what + ": " + why + ", " + (i + 1) + " times");
            // Said in CI as a warning, so that a source that needs its retries is seen before it needs one more.
            String mark = "true".equals(System.getenv("GITHUB_ACTIONS")) ? "::warning::" : "";
            System.err.println(mark + "fetch: " + what + ": " + why + "; try " + (i + 2) + " of " + (pauses.length + 1) + " in " + pauses[i] + " s");
            Thread.sleep(Duration.ofSeconds(Long.parseLong(pauses[i])));
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) != -1; ) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void delete(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (var all = Files.walk(folder)) {
            for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                p.toFile().setWritable(true); // git's objects are read-only, which Windows does not delete
                Files.delete(p);
            }
        }
    }
}
