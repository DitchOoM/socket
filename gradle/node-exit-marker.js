// Preloaded into every Node test process (build.gradle.kts, `nodeExitedByItself`): leaves started-<pid> when the process begins and done-<pid>
// when it ends, for Node runs 'exit' listeners on every end but a signal's. The test process alone: the programs a test starts inherit neither
// the folder nor this script's work, for some tests end theirs by a signal on purpose (:file's locks held by a process that dies).
const dir = process.env.NODE_EXIT_DIR;
if (dir) {
  delete process.env.NODE_EXIT_DIR;
  const fs = require('fs');
  try {
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(dir + '/started-' + process.pid, '');
    process.on('exit', function () {
      try { fs.writeFileSync(dir + '/done-' + process.pid, ''); } catch (e) { /* the check reports it */ }
    });
  } catch (e) { /* the check reports it */ }
}
