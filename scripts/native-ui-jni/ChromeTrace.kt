package app.smallthingz.reverb
fun main() {
    for (count in intArrayOf(-1,0,1,2,Int.MAX_VALUE)) for (flags in 0..2047)
        println(LibraryRouter.route(0x4c430000 or flags,count))
    for (flags in 0..63) println(LibraryRouter.route(0x4c4d0000, flags))
    for (flags in 0..1023) println(LibraryRouter.route(0x53540000, flags))
    for (flags in 0..4095) println(LibraryRouter.route(0x4f430000, flags))
    for (pager in 0..2047) println(LibraryRouter.route(0x4f430000, (pager shl 12) or 5))
}
