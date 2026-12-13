package dev.burooj.cockpitradio.calling

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug builds only (T-231): where this process and its busy threads run, read from /proc/self.
 * Android's cpuset and cpu cgroup decide which cores the speech threads may use; this is how the
 * speech probe sees them from inside the app while the phone is locked.
 */
object ProcSampler {
    data class ThreadStat(val tid: Int, val comm: String, val ticks: Long, val nice: Int, val cpu: Int)

    fun threads(): Map<Int, ThreadStat> =
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { dir ->
            val tid = dir.name.toIntOrNull() ?: return@mapNotNull null
            runCatching { parseStat(tid, File(dir, "stat").readText()) }.getOrNull()
        }.associateBy { it.tid }

    /** One line of /proc/<pid>/task/<tid>/stat; field n of proc(5) is at index n - 3 after the name. */
    fun parseStat(tid: Int, line: String): ThreadStat {
        val close = line.lastIndexOf(')')
        val comm = line.substring(line.indexOf('(') + 1, close)
        val f = line.substring(close + 2).trim().split(' ')
        return ThreadStat(tid, comm, f[11].toLong() + f[12].toLong(), f[16].toInt(), f[36].toInt())
    }

    fun majorFaults(): Long = File("/proc/self/stat").readText().let { s ->
        s.substring(s.lastIndexOf(')') + 2).trim().split(' ')[9].toLong()
    }

    fun cpusAllowed(path: String = "/proc/self/status"): String =
        runCatching { File(path).readLines().first { it.startsWith("Cpus_allowed_list:") }.substringAfter(':').trim() }
            .getOrDefault("?")

    /** controller -> path, e.g. cpuset -> /moderate, from /proc/self/cgroup. */
    fun cgroups(path: String = "/proc/self/cgroup"): Map<String, String> =
        runCatching {
            File(path).readLines().mapNotNull { line ->
                val parts = line.split(':', limit = 3)
                if (parts.size == 3 && parts[1].isNotEmpty()) parts[1] to parts[2] else null
            }.toMap()
        }.getOrDefault(emptyMap())

    fun memKb(): Map<String, Long> =
        runCatching {
            File("/proc/meminfo").readLines().mapNotNull { line ->
                val key = line.substringBefore(':')
                if (key in MEM_KEYS) key to line.substringAfter(':').trim().substringBefore(' ').toLong() else null
            }.toMap()
        }.getOrDefault(emptyMap())

    private val MEM_KEYS = setOf("MemFree", "MemAvailable", "SwapTotal", "SwapFree")

    /** Samples taken while one reply renders, and what they add up to. */
    class Recorder(private val startedAt: Long) {
        private var last = threads()
        private val samples = JSONArray()
        private val cpusets = sortedSetOf<String>()
        private val cpuGroups = sortedSetOf<String>()
        private val allowed = sortedSetOf<String>()
        private val busyCpuTicks = sortedMapOf<Int, Long>()
        private val busyThreadCpusets = sortedSetOf<String>()
        private val busyNice = sortedSetOf<Int>()
        private var importance = sortedSetOf<Int>()

        fun sample(now: Long, importanceNow: Int) {
            val cg = cgroups()
            val cpus = cpusAllowed()
            cg["cpuset"]?.let { cpusets += it }
            cg["cpu"]?.let { cpuGroups += it }
            allowed += cpus
            importance += importanceNow
            val current = threads()
            val busy = JSONArray()
            for ((tid, t) in current) {
                val ticks = t.ticks - (last[tid]?.ticks ?: t.ticks)
                if (ticks <= 0) continue
                val threadCpuset = cgroups("/proc/self/task/$tid/cgroup")["cpuset"] ?: "?"
                busyCpuTicks.merge(t.cpu, ticks) { a, b -> a + b }
                busyThreadCpusets += threadCpuset
                busyNice += t.nice
                busy.put(
                    JSONObject().put("tid", tid).put("name", t.comm).put("cpu", t.cpu).put("nice", t.nice)
                        .put("ticks", ticks).put("cpuset", threadCpuset)
                        .put("allowed", cpusAllowed("/proc/self/task/$tid/status")),
                )
            }
            last = current
            samples.put(
                JSONObject().put("t", now - startedAt).put("cpus", cpus).put("cpuset", cg["cpuset"])
                    .put("cpu_cg", cg["cpu"]).put("importance", importanceNow).put("busy", busy),
            )
        }

        fun summary(): JSONObject = JSONObject()
            .put("cpus_allowed", JSONArray(allowed.toList()))
            .put("cpusets", JSONArray(cpusets.toList()))
            .put("cpu_cgroups", JSONArray(cpuGroups.toList()))
            .put("importance", JSONArray(importance.toList()))
            .put("busy_thread_cpusets", JSONArray(busyThreadCpusets.toList()))
            .put("busy_nice", JSONArray(busyNice.toList()))
            .put("busy_cpu_ticks", JSONObject(busyCpuTicks.mapKeys { it.key.toString() }))
            .put("samples", samples)
    }
}
