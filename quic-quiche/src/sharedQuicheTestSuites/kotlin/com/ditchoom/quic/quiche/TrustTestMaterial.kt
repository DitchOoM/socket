package com.ditchoom.quic.quiche

/**
 * Two self-signed test authorities, made once with OpenSSL (P-256, valid for 100 years, `CA:TRUE`, the name `localhost`, no extended
 * key usage): each is its own root and serves as a server's certificate and as a client's.
 */
internal object TrustTestMaterial {
    const val NAMED_CERT = """-----BEGIN CERTIFICATE-----
MIIBlzCCAT6gAwIBAgIUJcov8EDCrfqKFn74xmGsiwaOu+4wCgYIKoZIzj0EAwIw
JjEkMCIGA1UEAwwbc29ja2V0IHRlc3QgYXV0aG9yaXR5IG5hbWVkMCAXDTI2MTIy
NjE4MDM1MVoYDzIxMjYxMjAyMTgwMzUxWjAmMSQwIgYDVQQDDBtzb2NrZXQgdGVz
dCBhdXRob3JpdHkgbmFtZWQwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATeEgN1
NYn7ANzxDdEYWGkEqBOm4Yj+Ph9eLC4wpa/RGRgt2cKUBhxQPSZkoiJegw5u7sKB
dKythVd+Svn6c4Two0gwRjAdBgNVHQ4EFgQU/E0vikYYU+HIRKFtA9Pp9pXetK4w
DwYDVR0TAQH/BAUwAwEB/zAUBgNVHREEDTALgglsb2NhbGhvc3QwCgYIKoZIzj0E
AwIDRwAwRAIgdfV4Y0mOyR4SKHScxIRQIdc7USSIEHniGcaXjS/Mc3wCIF1WVk61
ekOUNJ2mwtjb32j+9Y/M6tZYQ/KnbwRRL3LU
-----END CERTIFICATE-----"""

    const val NAMED_KEY = """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgfbhqcc+M35ano9V1
mBe+DK80hwZQlNAxxgYRa2TGlLKhRANCAATeEgN1NYn7ANzxDdEYWGkEqBOm4Yj+
Ph9eLC4wpa/RGRgt2cKUBhxQPSZkoiJegw5u7sKBdKythVd+Svn6c4Tw
-----END PRIVATE KEY-----"""

    const val OTHER_CERT = """-----BEGIN CERTIFICATE-----
MIIBmDCCAT6gAwIBAgIUBQMtTA5J/XqcsvMtRjpCM4IzUXUwCgYIKoZIzj0EAwIw
JjEkMCIGA1UEAwwbc29ja2V0IHRlc3QgYXV0aG9yaXR5IG90aGVyMCAXDTI2MTIy
NjE4MDM1MVoYDzIxMjYxMjAyMTgwMzUxWjAmMSQwIgYDVQQDDBtzb2NrZXQgdGVz
dCBhdXRob3JpdHkgb3RoZXIwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATNPiil
fFxPEb3IaZOdaxdIATW21GSzbSi1FMxHUUPqZxd0p7/SQVfr/AJFXMj2lYP+ojvv
5eUCEqg+KGanWVSzo0gwRjAdBgNVHQ4EFgQUN0tZfy4Q5PYfgsn6IDMbexUBYc4w
DwYDVR0TAQH/BAUwAwEB/zAUBgNVHREEDTALgglsb2NhbGhvc3QwCgYIKoZIzj0E
AwIDSAAwRQIhANO7Yp/1fJAtJIU81UYYlaLBhmHI5ZUyY01IdXln4wXhAiADpAhK
Y+ajI16I3N3q72Eg68JyH7938FOQKCwbmGLxpg==
-----END CERTIFICATE-----"""

    const val OTHER_KEY = """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgWvYU19Au6f8HaG/Y
7qs7k42sOrxuV/erRiRn1ebsRz6hRANCAATNPiilfFxPEb3IaZOdaxdIATW21GSz
bSi1FMxHUUPqZxd0p7/SQVfr/AJFXMj2lYP+ojvv5eUCEqg+KGanWVSz
-----END PRIVATE KEY-----"""

    /** What a directory of certificates calls [OTHER_CERT]: its subject's hash (`openssl x509 -hash`). */
    const val OTHER_HASHED_NAME = "167b46ad.0"
}
