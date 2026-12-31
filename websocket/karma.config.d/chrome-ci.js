// On a CI runner (GitHub Actions sets CI) Chrome's sandbox needs user namespaces the runner image restricts.
if (process.env.CI) {
    config.customLaunchers = Object.assign({}, config.customLaunchers, {
        ChromeHeadlessCI: { base: 'ChromeHeadless', flags: ['--no-sandbox'] },
    })
    config.browsers = ['ChromeHeadlessCI']
}
