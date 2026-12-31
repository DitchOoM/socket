package com.ditchoom.tcp

/** A P-256 key whose first byte is zero, as LibreSSL 3.3.6 writes it: 31 bytes. A test key, with its own certificate until 2126. */
internal object ShortEcKey {
    const val KEY: String = """-----BEGIN PRIVATE KEY-----
MIGGAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBGwwagIBAQQfO9dgb8+FT5b3KM5n
QdzNPYImYUAJWF5qDSOda+ddoqFEA0IABG2D1nOtMkHxpMqxYG62d+makPm56b3x
Vq473Yhew1nl6gG95eeIbPL72I8i6nSfygX4oobuEa9Xb2J/HvFKrZI=
-----END PRIVATE KEY-----
"""

    const val CERT: String = """-----BEGIN CERTIFICATE-----
MIIBbDCCARKgAwIBAgIJAOj4aqBNIx3bMAoGCCqGSM49BAMCMBQxEjAQBgNVBAMM
CWxvY2FsaG9zdDAgFw0yNjEyMzExMDAzMTBaGA8yMTI2MTIwNzEwMDMxMFowFDES
MBAGA1UEAwwJbG9jYWxob3N0MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEbYPW
c60yQfGkyrFgbrZ36ZqQ+bnpvfFWrjvdiF7DWeXqAb3l54hs8vvYjyLqdJ/KBfii
hu4Rr1dvYn8e8UqtkqNLMEkwFAYDVR0RBA0wC4IJbG9jYWxob3N0MBMGA1UdJQQM
MAoGCCsGAQUFBwMBMAwGA1UdEwEB/wQCMAAwDgYDVR0PAQH/BAQDAgeAMAoGCCqG
SM49BAMCA0gAMEUCIQCaRBL63sNZpPlqs2/HtWz6S6fDvzDPgrsReoj7rBMqnAIg
IjodGyfxUsEUrgT2W47zmWdOdCaz7waVsQ0MaUr3/fA=
-----END CERTIFICATE-----
"""
}
