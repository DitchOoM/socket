package app

class Mine : com.ditchoom.io.ByteLink {
    override suspend fun closeWrite(): Outcome<Unit, Failure> = Outcome.Ok
}
