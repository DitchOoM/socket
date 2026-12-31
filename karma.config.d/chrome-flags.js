// KARMA_CHROME_FLAGS (words separated by spaces) starts the headless Chrome of a browser test run with more flags: the WebTransport interop
// lane records Chrome's net log with it (webtransport/scripts/browser-interop.sh). Without the variable nothing changes.
const chromeFlags = (process.env.KARMA_CHROME_FLAGS || "").split(" ").filter(Boolean)
if (chromeFlags.length > 0) {
    config.set({
        customLaunchers: Object.assign({}, config.customLaunchers, {
            ChromeHeadlessWithFlags: { base: "ChromeHeadless", flags: chromeFlags },
        }),
        browsers: config.browsers.map((name) => (name === "ChromeHeadless" ? "ChromeHeadlessWithFlags" : name)),
    })
}
