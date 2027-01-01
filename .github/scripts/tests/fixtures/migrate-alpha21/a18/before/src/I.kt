package app

import com.ditchoom.transport.InsecureTlsApi

@OptIn(InsecureTlsApi::class)
fun i() = CertificateCheck.Skipped

@OptIn(com.ditchoom.transport.InsecureTlsApi::class)
fun j() = CertificateCheck.Skipped
