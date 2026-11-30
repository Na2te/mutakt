// Compile the same source with and without mutakt. Only classify is instrumented.
fun classify(value: Int, pivot: Int): Int {
    var bits = 0
    if (value < pivot) bits = bits or 1
    if (value >= 0) bits = bits or 2
    if (value <= 37) bits = bits or 4
    if ((value and 63) > 16) bits = bits or 8
    if (value > -pivot) bits = bits or 16
    if ((value and 127) >= (pivot and 127)) bits = bits or 32
    return bits
}

@Suppress("mutakt")
private val values = java.util.Random(1977).let { random -> IntArray(16_384) { random.nextInt(256) - 128 } }

@Suppress("mutakt")
fun batch(rounds: Int): Long {
    var sum = 0L
    for (round in 0 until rounds) {
        val pivot = (round and 127) - 64
        for (value in values) sum += classify(value, pivot)
    }
    return sum
}

@Suppress("mutakt")
fun main(args: Array<String>) {
    val rounds = args[0].toInt()
    val warmups = args[1].toInt()
    val samples = args[2].toInt()
    val expected = args[3].toLong()
    val start = System.nanoTime()
    val first = classify(0, 0)
    val firstNanos = System.nanoTime() - start
    println("$firstNanos\t$first")
    repeat(warmups + samples) { iteration ->
        val start = System.nanoTime()
        val checksum = batch(rounds)
        val elapsed = System.nanoTime() - start
        check(checksum == expected) { "checksum $checksum differs from the source oracle $expected" }
        if (iteration >= warmups) println("$elapsed\t$checksum")
    }
}
