# Guide

A call answers `Outcome<T>` in prose, which stays.

```kotlin
suspend fun first(): Outcome<String, Failure> = Outcome.ok("a")
val text = "Outcome<Int>"
```

```java
Outcome<String> notKotlin;
```

```kotlin skip="alpha20"
suspend fun history(): Outcome<String> = TODO()
```

```kotlin given="serve: suspend (FilePath) -> Outcome<Unit, Failure>, note: String = \"Outcome<Int>\""
serve(dir)
```
