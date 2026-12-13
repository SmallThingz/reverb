package android.os

object Process { const val THREAD_PRIORITY_AUDIO = 0 }
class HandlerThread(name: String, priority: Int) {
    val looper = Looper()
    fun start() {}
    fun quitSafely() {}
}
class Looper {
    val thread = Thread()
    fun quitSafely() {}
    companion object {
        val writer = Looper()
        fun myLooper() = writer
    }
}
class Handler(val looper: Looper) {
    val queue = ArrayDeque<Runnable>()
    var posts = 0
    var delay = 0L
    var reject = false
    fun post(task: Runnable) = postDelayed(task, 0)
    fun postDelayed(task: Runnable, millis: Long): Boolean {
        if (reject) return false
        posts++
        delay = millis
        queue.addLast(task)
        return true
    }
    fun removeCallbacks(task: Runnable) { queue.removeAll { it === task } }
    fun step() = queue.removeFirst().run()
    fun drain() { while (queue.isNotEmpty()) step() }
}
