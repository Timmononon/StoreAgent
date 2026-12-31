package storeagent.identity;

import com.sun.management.OperatingSystemMXBean;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.lang.management.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import jdk.jfr.Recording;
import jdk.jfr.consumer.*;

/** Event allowlist excludes environment, JVM options, system properties and request contents. */
final class UsageLoadProfile implements AutoCloseable {
  private static final long MIB = 1024 * 1024;
  private final Recording jfr = new Recording();
  private final OperatingSystemMXBean os =
      ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
  private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
  private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();
  private final Path file;
  private final MeterRegistry meters;
  private final long started, cpu;
  private final Map<String, Long> before;
  private long peakUsed, peakCommitted, peakThreads;
  private int samples;
  private Map<String, Long> threadStates = Map.of();

  UsageLoadProfile(Path folder, String name, MeterRegistry meters) {
    this.meters = meters;
    file = folder.resolve(name + ".jfr");
    jfr.setMaxSize(64 * MIB);
    jfr.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(20));
    jfr.enable("jdk.ObjectAllocationSample").withStackTrace().with("throttle", "100/s");
    jfr.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ofMillis(10)).withStackTrace();
    jfr.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ofMillis(10)).withStackTrace();
    jfr.enable("jdk.GarbageCollection");
    jfr.enable("jdk.GCPhasePause");
    jfr.enable("jdk.GCHeapSummary");
    jfr.start();
    before = counters();
    cpu = os.getProcessCpuTime();
    started = System.nanoTime();
    sample();
  }

  private Map<String, Long> counters() {
    var result = new TreeMap<String, Long>();
    var aggregate = meters.find("storeagent.usage.aggregate").timer();
    if (aggregate != null) result.put("aggregates", aggregate.count());
    for (var meter : meters.find("storeagent.usage.cache").counters())
      result.put(meter.getId().getTag("result"), (long) meter.count());
    for (String name : List.of("joined", "rejected", "timeouts")) {
      var meter = meters.find("storeagent.usage." + name).counter();
      if (meter != null) result.put(name, (long) meter.count());
    }
    return result;
  }

  void sample() {
    MemoryUsage heap = memory.getHeapMemoryUsage();
    peakUsed = Math.max(peakUsed, heap.getUsed());
    peakCommitted = Math.max(peakCommitted, heap.getCommitted());
    peakThreads = Math.max(peakThreads, threads.getThreadCount());
    if (++samples == 5) {
      var counts = new TreeMap<String, Long>();
      for (ThreadInfo thread : threads.dumpAllThreads(false, false, 8)) {
        String group = thread.getThreadName().startsWith("usage-query-") ? "query." : "other.";
        counts.merge(group + thread.getThreadState(), 1L, Long::sum);
      }
      threadStates = counts;
    }
  }

  Map<String, Object> finish() throws IOException {
    sample();
    long elapsed = System.nanoTime() - started;
    long cpuUsed = os.getProcessCpuTime() - cpu;
    jfr.stop();
    jfr.dump(file);
    var result = new LinkedHashMap<String, Object>();
    result.put("java", System.getProperty("java.version"));
    result.put("logical_cpus", os.getAvailableProcessors());
    result.put(
        "gc",
        ManagementFactory.getGarbageCollectorMXBeans().stream()
            .map(MemoryManagerMXBean::getName)
            .toList());
    result.put("wall_ms", elapsed / 1_000_000L);
    result.put("cpu_ms", cpuUsed / 1_000_000L);
    result.put("avg_cpu_cores", cpuUsed / (double) elapsed);
    result.put("max_heap_mib", memory.getHeapMemoryUsage().getMax() / MIB);
    result.put("peak_used_mib", peakUsed / (double) MIB);
    result.put("peak_committed_mib", peakCommitted / (double) MIB);
    result.put("peak_platform_threads", peakThreads);
    result.put("platform_snapshot", threadStates);
    var delta = counters();
    delta.replaceAll((key, value) -> value - before.getOrDefault(key, 0L));
    result.put("usage", delta);
    long gc = 0, pauses = 0, longest = 0, pinned = 0, blocked = 0;
    var allocations = new HashMap<String, Long>();
    var sites = new HashMap<String, Long>();
    var sampledThreads = new HashSet<Long>();
    try (var recording = new RecordingFile(file)) {
      while (recording.hasMoreEvents()) {
        var event = recording.readEvent();
        switch (event.getEventType().getName()) {
          case "jdk.GarbageCollection" -> gc++;
          case "jdk.GCPhasePause" -> {
            long time = event.getDuration().toNanos();
            pauses += time;
            longest = Math.max(longest, time);
          }
          case "jdk.VirtualThreadPinned" -> pinned++;
          case "jdk.JavaMonitorEnter" -> blocked++;
          case "jdk.ObjectAllocationSample" -> {
            // The first weighted sample of a pre-existing thread may include work before JFR
            // started.
            if (event.getThread() == null
                || sampledThreads.add(event.getThread().getJavaThreadId())) continue;
            long weight = event.getLong("weight");
            allocations.merge(event.getClass("objectClass").getName(), weight, Long::sum);
            if (event.getStackTrace() != null)
              for (var frame : event.getStackTrace().getFrames()) {
                if (!frame.isJavaFrame()) continue;
                var method = frame.getMethod();
                String type = method.getType().getName();
                if (type.startsWith("storeagent.identity.") && !type.contains("$$")) {
                  sites.merge(
                      type.substring("storeagent.identity.".length()) + "." + method.getName(),
                      weight,
                      Long::sum);
                  break;
                }
              }
          }
        }
      }
    }
    result.put("collections", gc);
    result.put("gc_pause_ms", pauses / 1e6);
    result.put("longest_pause_ms", longest / 1e6);
    result.put("pinned_10ms", pinned);
    result.put("monitor_enter_10ms", blocked);
    result.put("allocation_classes_weight_bytes", top(allocations));
    result.put("allocation_sites_weight_bytes", top(sites));
    return result;
  }

  private static Map<String, Long> top(Map<String, Long> counts) {
    var result = new LinkedHashMap<String, Long>();
    counts.entrySet().stream()
        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
        .limit(5)
        .forEach(e -> result.put(e.getKey(), e.getValue()));
    return result;
  }

  @Override
  public void close() {
    jfr.close();
  }
}
