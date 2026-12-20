import java.lang.management.ManagementFactory

fun main(args: Array<String>) {
    val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    check(bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled) {
        "Thread allocation tracking must be enabled for the JVM measurement"
    }
    val thread = Thread.currentThread().id
    probe(args) { bean.getThreadAllocatedBytes(thread) }
}
