package app.smallthingz.reverb
fun main() {
    for (count in intArrayOf(-1,0,1,2,Int.MAX_VALUE)) for (flags in 0..2047)
        println(LibraryRouter.route(0x4c430000 or flags,count))
    for (flags in 0..63) println(LibraryRouter.route(0x4c4d0000, flags))
    for (flags in 0..1023) println(LibraryRouter.route(0x53540000, flags))
    for (flags in 0..4095) println(LibraryRouter.route(0x4f430000, flags))
    for (pager in 0..2047) println(LibraryRouter.route(0x4f430000, (pager shl 12) or 5))
    for (count in intArrayOf(-1, 0, 7, 8)) for (flags in 0..255)
        println(LibraryRouter.duration(0x51540000, count, 8, flags))
    for (limit in intArrayOf(-1, 0, 59, 60, 120)) for (flags in 0..511)
        println(LibraryRouter.duration(0x51540001, 60, limit, flags or (limit.coerceAtLeast(1) shl 9)))
    for (slot in 0..10) for (width in intArrayOf(0, 199, 1081)) for (height in intArrayOf(0, 421, 2321))
        for (density in floatArrayOf(1f, 1.5f, 2.625f, 3.5f)) for (child in intArrayOf(-1, 0, 100, 201))
            println(LibraryRouter.layout(slot, width, height, density, 3, 91, 4, 89, 128, child, 95))
}
