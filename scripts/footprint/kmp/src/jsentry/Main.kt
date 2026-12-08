package fp.app
external val process: dynamic
fun main() { val a = process.argv; println(probe((a.length as Int), a[0].toString())) }
