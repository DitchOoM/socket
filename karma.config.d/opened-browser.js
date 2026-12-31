// KARMA_OPENED_BROWSER is a command that opens a browser on a page and returns at once: Safari on macOS and in an iOS simulator, which have no
// headless mode and no process of ours to hold (webtransport/scripts/safari.sh). Karma runs `<command> open <url>`, waits for the page to say
// that it is there, and runs `<command> close` at the end, also when no page came. Without the variable nothing changes.
// KARMA_PAGE_LOG names a file for what the page says, each line as it comes: Kotlin's reporter writes the console of a test only when the test is over,
// so of a page that hangs or is lost there would be nothing.
if (process.env.KARMA_OPENED_BROWSER) {
    const { execFile } = require("child_process")
    const { appendFileSync } = require("fs")
    const lid = { timeout: 60000, killSignal: "SIGKILL" }

    const pageSays = (what) => {
        if (process.env.KARMA_PAGE_LOG) appendFileSync(process.env.KARMA_PAGE_LOG, `${new Date().toISOString()} ${what}\n`)
    }

    const OpenedBrowser = function (name, emitter, baseLauncherDecorator, captureTimeoutLauncherDecorator, retryLauncherDecorator) {
        baseLauncherDecorator(this)
        captureTimeoutLauncherDecorator(this)
        retryLauncherDecorator(this)
        this.name = name
        const run = (args, then) => {
            execFile(process.env.KARMA_OPENED_BROWSER, args, lid, (failure, out, err) => {
                console.log(`[opened-browser] ${args.join(" ")}: ${failure ? failure.message : "ok"} ${out}${err}`.trim())
                then(failure)
            })
        }
        emitter.on("browser_register", (browser) => pageSays(`page is there: ${browser.name}`))
        emitter.on("browser_log", (browser, log, type) => pageSays(`${type}: ${log}`))
        emitter.on("browser_error", (browser, error) => pageSays(`error: ${typeof error === "string" ? error : JSON.stringify(error)}`))
        emitter.on("spec_complete", (browser, result) => {
            const verdict = result.skipped ? "skipped" : result.success ? "passed" : `FAILED ${result.log.join(" ")}`
            pageSays(`test ${result.description}: ${verdict}, ${result.time} ms`)
        })
        this.on("start", (url) => {
            run(["open", url], (failure) => {
                // Karma opens it again, `retryLimit` times.
                if (failure && this.state === this.STATE_BEING_CAPTURED) this._done("cannot open the page")
            })
        })
        this.on("kill", (closed) => {
            run(["close"], () => {
                this._done()
                closed()
            })
        })
    }
    OpenedBrowser.$inject = ["name", "emitter", "baseLauncherDecorator", "captureTimeoutLauncherDecorator", "retryLauncherDecorator"]

    config.plugins.push({ "launcher:OpenedBrowser": ["type", OpenedBrowser] })
    config.set({
        browsers: ["OpenedBrowser"],
        // A page of an earlier run that is still open must not find this run's Karma: each run has a port of its own.
        port: Number(process.env.KARMA_PORT || config.port),
        // The first page of a simulator that has just booted takes long.
        captureTimeout: 120000,
        retryLimit: 1,
        // Longer than one test may take (Mocha's limit), so a hang names its test.
        browserNoActivityTimeout: 60000,
    })
}
