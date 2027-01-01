package app

import com.ditchoom.transport.tls.InsecureTlsApi

@OptIn(InsecureTlsApi::class)
fun i() = CertificateCheck.Skipped

@OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class)
fun j() = CertificateCheck.Skipped
