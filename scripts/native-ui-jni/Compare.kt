package app.smallthingz.reverb

import java.io.DataOutputStream
import java.io.File
import kotlin.random.Random

fun main(args: Array<String>) {
    val random = Random(127)
    val router = LibraryRouter
    DataOutputStream(File(args[0]).outputStream().buffered()).use { output ->
        for (gesture in -1..4) for (flags in 0..255) output.writeInt(router.route(gesture, flags))
        for (bits in 0..15) {
            output.writeInt(router.reveal(bits and 1 != 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0))
        }
        var state = 0L
        repeat(16000) { i ->
            val count = if (i % 3 == 0) random.nextInt() else random.nextInt(700)
            val index = if (i % 2 == 0) random.nextInt(-2, 702) else random.nextInt()
            val offset = random.nextInt()
            val keyed = random.nextBoolean()
            output.writeInt(router.placement(count, keyed, index))
            output.writeLong(router.save(keyed, index, offset, random.nextInt(), random.nextInt()))
            state = router.navigate(state, random.nextInt(-2, 28), random.nextInt(-1, 8),
                Float.fromBits(random.nextInt()), Float.fromBits(random.nextInt()))
            output.writeLong(state)
            output.writeInt(router.duration(random.nextInt(-2, 5), random.nextInt(-1, 20_000),
                random.nextInt(-1, 20_000), random.nextInt(128)))
            output.writeInt(router.draft(i % 6, random.nextInt(-1, 9),
                random.nextBoolean(), random.nextBoolean(), random.nextBoolean()))
        }
    }
    println("81,552 scalar JNI results")
}
