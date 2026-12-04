package aeonics.monitoring;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import aeonics.Boot;
import aeonics.data.Data;
import aeonics.entity.Probe;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.manager.Config;
import aeonics.manager.Executor;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Monitor;
import aeonics.manager.Scheduler;
import aeonics.manager.Scheduler.Task;

/**
 * Data is stored in a storage as JSON objects.
 * <ul>
 * <li><b>[year].json</b> contains the daily aggregates for a calendar year (365 data points), each completed with an
 * hour when the hour ends.</li>
 * <li><b>.day</b> contains the hourly aggregates for the current calendar day (24 data points), each updated with
 * every sample.</li>
 * <li><b>.hour</b> contains the 10s interval raw data points for the current clock hour (360 data points).</li>
 * <li><b>.metadata</b> contains information about the current hour and current day for consistency across reboots.</li>
 * </ul>
 * 
 * The threads are summed by executor pool (Priority, Normal, Background, and Other for every other thread): a pool
 * shows the load and the contention of a kind of work, where a thread id or name means nothing from one run to the
 * other.
 * An aggregate holds, per group (the network, each pool), the count of samples <code>n</code>, and per metric
 * <code>min, max, sum, avg, std</code> and <code>m2</code>, the sum of squared deviations that lets aggregates merge
 * without the raw values. A sum stays at the largest value rather than overflow.
 */
public class Monitoring 
{
	private AtomicBoolean enabled = new AtomicBoolean(false);
	public void setup()
	{
		Manager.of(Config.class).watch(Monitor.class, "enabled", (key, value) ->
		{
			enabled.set(value.asBool());
			
			if( mx.isThreadCpuTimeSupported() )
			{
				mx.setThreadCpuTimeEnabled(enabled.get());
				Manager.of(Logger.class).config(Monitor.class, "Thread activity monitoring enabled: " + enabled);
			}
			if( mx.isThreadContentionMonitoringSupported() )
			{
				mx.setThreadContentionMonitoringEnabled(enabled.get());
				Manager.of(Logger.class).config(Monitor.class, "Thread contention monitoring enabled: " + enabled);
			}
			
			if( enabled.get() )
			{
				new Probe() {}
					.template()
					.summary("Usage")
					.description("This probe returns the cpu, waiting and blocking times in nanoseconds for all threads in the system.")
					.create()
					.source(() ->
					{
						List<Long> ids = Arrays.stream(mx.getAllThreadIds()).boxed().collect(Collectors.toList());
						Data lvl1 = Data.map();
						
						for( long threadId : ids )
						{
							ThreadInfo info = mx.getThreadInfo(threadId);
							if( info == null ) continue;
							
							if( !lvl1.containsKey(""+threadId) )
								lvl1.put(""+threadId, Data.map().put("name", info.getThreadName()));
							Data lvl2 = lvl1.get(""+threadId);
							
							if( mx.isThreadCpuTimeSupported() && mx.isThreadCpuTimeEnabled() )
							{
								lvl2.put("cpu_time", mx.getThreadCpuTime(threadId));
							}
							
							if( mx.isThreadContentionMonitoringSupported() && mx.isThreadContentionMonitoringEnabled() )
							{
								lvl2.put("blocked_count", info.getBlockedCount());
								lvl2.put("blocked_time", info.getBlockedTime() * 1_000_000);
								lvl2.put("waited_count", info.getWaitedCount());
								lvl2.put("waited_time", info.getWaitedTime() * 1_000_000);
							}
						}
						
						return lvl1;
					})
					.name("usage");
			}
			else
			{
				Registry.of(Probe.class).remove("usage");
				forget();
			}
		});
		
		// next multiple of 10sec
		ZonedDateTime first = ZonedDateTime.ofInstant(
			Instant.ofEpochSecond(
				((ZonedDateTime.now().toEpochSecond() / 10) + 1) * 10
			),
			ZonedDateTime.now().getZone()
		);
		
		Manager.of(Scheduler.class).every(Task.of("Monitoring Tick", this::tick), 10, ChronoUnit.SECONDS, first);
	}
	
	/**
	 * Prints the number on 2 digits with eventual leading zero if needed
	 * @param value the number
	 * @return number with leading zero
	 */
	private String leadingZeroes(int value)
	{
		if( value >= 10 ) return String.valueOf(value);
		else if( value >= 1 ) return "0" + value;
		else return "00";
	}
	
	/**
	 * Get the storage for monitoring
	 * @return the storage
	 */
	private Storage.Type storage()
	{
		return Registry.of(Storage.class).get(Manager.of(Config.class).get(Monitor.class, "storage").asString());
	}
	
	/**
	 * The metrics of the network usage, one value of each per sample
	 */
	private static final String[] NETWORK = { "read", "write", "connect" };
	
	/**
	 * The metrics of a thread, one value of each per sample
	 */
	private static final String[] THREAD = { "cpu_time", "blocked_count", "blocked_time", "waited_count", "waited_time" };
	
	/**
	 * Forgets the reference values of the last sample, so that the first sample after monitoring is enabled again
	 * only sets the reference, and never holds the whole disabled period
	 */
	private synchronized void forget()
	{
		_previousThreadInfo = Data.map();
		_previousNetworkInfo = Data.map();
	}
	
	private synchronized void tick(ZonedDateTime time)
	{
		if( !enabled.get() ) return;
		
		try
		{
			// the first sample after a start holds the totals since the counters started, not the last 10 seconds: it
			// only sets the reference of the next one
			boolean first = _previousThreadInfo.isEmpty() && _previousNetworkInfo.isEmpty();
			Data data = Data.map().put("threads", getThreadCPU()).put("network", getNetworkUsage());
			if( first ) return;
			record(storage(), time.minusSeconds(5), data);
		}
		catch(Exception e)
		{
			Manager.of(Logger.class).info(Monitoring.class, e);
		}
	}
	
	/**
	 * Records a sample: the raw values are added to the current hour, and the sample is merged at once into the
	 * aggregate of its hour, so that no aggregation ever reads the raw values back. When the hour changes, the
	 * aggregate of the hour that ended is merged into the aggregate of its day, in the file of its year, whenever the
	 * next sample comes, after a restart included.
	 * @param s the monitoring storage
	 * @param time the time of the sample
	 * @param data the raw values: the threads and the network usage since the previous sample
	 */
	private void record(Storage.Type s, ZonedDateTime time, Data data)
	{
		Data meta = s.getData(".metadata");
		boolean known = meta != null && !meta.isEmpty();
		boolean dayChanged = !known
			|| meta.asInt("year") != time.getYear()
			|| meta.asInt("month") != time.getMonthValue()
			|| meta.asInt("day") != time.getDayOfMonth();
		boolean hourChanged = dayChanged || meta.asInt("hour") != time.getHour();
		
		if( hourChanged )
		{
			// the hour that ended goes into its day before its values are cleared
			if( known )
			{
				Data ended = map(s.getData(".day")).get("h" + leadingZeroes(meta.asInt("hour")));
				if( ended != null && !ended.isEmpty() )
				{
					String file = meta.asInt("year") + ".json";
					String day = "m" + leadingZeroes(meta.asInt("month")) + "d" + leadingZeroes(meta.asInt("day"));
					Data year = s.getData(file);
					if( year == null || !year.isMap() ) year = Data.map();
					s.put(file, year.put(day, merge(year.get(day), ended)));
				}
			}
			if( dayChanged ) s.put(".day", Data.map());
			// back to an hour of the same day, as when the clock goes back: that hour is already in its day
			else
			{
				Data day = map(s.getData(".day"));
				day.remove("h" + leadingZeroes(time.getHour()));
				s.put(".day", day);
			}
			s.put(".hour", Data.map());
			s.put(".metadata", Data.map()
				.put("boot", Boot.BOOT_TIME)
				.put("year", time.getYear())
				.put("month", time.getMonthValue())
				.put("day", time.getDayOfMonth())
				.put("hour", time.getHour()));
		}
		
		String key = "m" + leadingZeroes(time.getMinute()) + "s" + leadingZeroes(time.getSecond() / 10 * 10);
		s.put(".hour", map(s.getData(".hour")).put(key, data));
		
		String hour = "h" + leadingZeroes(time.getHour());
		Data day = map(s.getData(".day"));
		s.put(".day", day.put(hour, merge(day.get(hour), sample(data))));
	}
	
	/**
	 * Returns stored data as a map, an empty one when it is missing or is not a map
	 * @param data the stored data
	 * @return the map
	 */
	private static Data map(Data data)
	{
		return data == null || !data.isMap() ? Data.map() : data;
	}
	
	/**
	 * Returns the aggregate of a single sample: each metric is a statistic of one value
	 * @param data the raw values: the threads and the network usage
	 * @return the aggregate of the sample
	 */
	private static Data sample(Data data)
	{
		Data threads = Data.map();
		for( Map.Entry<String, Data> thread : data.get("threads").entrySet() )
			threads.put(thread.getKey(), single(thread.getValue(), THREAD).put("name", thread.getValue().get("name")));
		Data aggregate = Data.map().put("threads", threads);
		if( !data.get("network").isEmpty() ) aggregate.put("network", single(data.get("network"), NETWORK));
		return aggregate;
	}
	
	/**
	 * Returns a group of statistics of one value each
	 * @param values the value of each metric
	 * @param metrics the metrics
	 * @return the group: its count of samples, and a statistic per metric
	 */
	private static Data single(Data values, String[] metrics)
	{
		Data group = Data.map().put("n", 1);
		for( String metric : metrics )
		{
			long v = values.asLong(metric);
			group.put(metric, Data.map().put("sum", v).put("min", v).put("max", v).put("avg", (double) v).put("m2", 0.0).put("std", 0.0));
		}
		return group;
	}
	
	/**
	 * Merges two aggregates of the threads and the network usage, each pool of threads with its own
	 * @param a the first aggregate, kept and returned, or null or empty for none
	 * @param b the second aggregate
	 * @return the merged aggregate
	 */
	private static Data merge(Data a, Data b)
	{
		if( a == null || a.isEmpty() ) a = Data.map().put("threads", Data.map());
		Data threads = a.get("threads");
		if( !threads.isMap() ) { threads = Data.map(); a.put("threads", threads); }
		for( Map.Entry<String, Data> thread : b.get("threads").entrySet() )
		{
			Data merged = merge(threads.get(thread.getKey()), thread.getValue(), THREAD);
			threads.put(thread.getKey(), merged.put("name", thread.getValue().get("name")));
		}
		if( b.get("network").isMap() && !b.get("network").isEmpty() )
			a.put("network", merge(a.get("network"), b.get("network"), NETWORK));
		return a;
	}
	
	/**
	 * Merges two groups of statistics with the parallel form of Welford's algorithm: the counts, sums, extremes,
	 * means and sums of squared deviations combine without the values themselves. A sum that would overflow stays at
	 * the largest value.
	 * @param a the first group, kept and returned, or null or empty for none
	 * @param b the second group
	 * @param metrics the metrics of the groups
	 * @return the merged group
	 */
	private static Data merge(Data a, Data b, String[] metrics)
	{
		long nb = b.asLong("n");
		if( a == null || a.isEmpty() || a.asLong("n") <= 0 ) return b.clone();
		if( nb <= 0 ) return a;
		long na = a.asLong("n");
		long n = na + nb;
		for( String metric : metrics )
		{
			Data x = a.get(metric);
			Data y = b.get(metric);
			double delta = y.asDouble("avg") - x.asDouble("avg");
			double m2 = x.asDouble("m2") + y.asDouble("m2") + delta * delta * ((double) na * nb / n);
			long sum;
			try { sum = Math.addExact(x.asLong("sum"), y.asLong("sum")); }
			catch(ArithmeticException e) { sum = x.asLong("sum") > 0 ? Long.MAX_VALUE : Long.MIN_VALUE; }
			x.put("sum", sum)
				.put("min", Math.min(x.asLong("min"), y.asLong("min")))
				.put("max", Math.max(x.asLong("max"), y.asLong("max")))
				.put("avg", x.asDouble("avg") + delta * ((double) nb / n))
				.put("m2", m2)
				.put("std", Math.sqrt(m2 / n));
		}
		return a.put("n", n);
	}
	
	private ThreadMXBean mx = ManagementFactory.getThreadMXBean();
	private Data _previousThreadInfo = Data.map();
	
	/**
	 * Returns the executor pool of a thread
	 * @param thread the thread, or null
	 * @return Priority, Normal or Background, or Other for a thread of no executor pool
	 */
	private static String pool(Thread thread)
	{
		Executor executor = Manager.of(Executor.class);
		if( thread == null || executor == null ) return "Other";
		if( executor.isPriority(thread) ) return "Priority";
		if( executor.isNormal(thread) ) return "Normal";
		if( executor.isBackground(thread) ) return "Background";
		return "Other";
	}
	
	/**
	 * Returns the thread metrics since last call, summed by pool: a thread id or name means nothing from one run to
	 * the other, its pool does, and a pool shows the load and the contention of a kind of work
	 * @return thread metrics since last call, by pool
	 */
	private synchronized Data getThreadCPU()
	{
		// every thread of the JVM, from the root thread group, to find the pool of each thread the probe reports
		ThreadGroup group = Thread.currentThread().getThreadGroup();
		while( group.getParent() != null ) group = group.getParent();
		Thread[] threads = new Thread[group.activeCount() * 2];
		group.enumerate(threads, true);
		Map<Long, Thread> byId = Arrays.stream(threads).filter(t -> t != null).collect(Collectors.toMap(Thread::getId, t -> t, (a, b) -> a));
		
		Probe.Type p = Registry.of(Probe.class).get("usage");
		if( p == null ) return Data.map();
		Data currentThreadInfo = Data.map();
		try { currentThreadInfo = p.report(); } catch(Exception t) { return Data.map(); }
		
		Data pools = Data.map();
		for( Map.Entry<String, Data> thread : currentThreadInfo.entrySet() )
		{
			Data now = thread.getValue();
			if( now == null || now.isEmpty() ) continue;
			
			Data last = _previousThreadInfo.get(thread.getKey());
			Thread live = null;
			try { live = byId.get(Long.parseLong(thread.getKey())); }
			catch(NumberFormatException e) { /* not a thread id: Other */ }
			String name = pool(live);
			Data sum = pools.get(name);
			if( sum == null || !sum.isMap() )
			{
				sum = Data.map().put("name", name);
				for( String metric : THREAD ) sum.put(metric, 0L);
				pools.put(name, sum);
			}
			for( String metric : THREAD )
			{
				long past = last == null || !last.containsKey(metric) ? 0 : last.asLong(metric);
				long current = now.containsKey(metric) ? now.asLong(metric) : 0;
				// a negative reading (a thread that ended while it was read) or a counter that went back adds nothing
				sum.put(metric, sum.asLong(metric) + increase(past, current));
			}
		}
		
		_previousThreadInfo = currentThreadInfo;
		return pools;
	}

	/**
	 * Returns the increase of a counter between two readings, nothing for a negative reading or a counter that went back
	 * @param past the previous reading
	 * @param current the current reading
	 * @return the increase, or 0
	 */
	private static long increase(long past, long current)
	{
		return past < 0 || current < 0 || current < past ? 0 : current - past;
	}
	
	private Data _previousNetworkInfo = Data.map();
	
	/**
	 * Returns the network usage since last call
	 * @return network usage since last call
	 */
	private synchronized Data getNetworkUsage()
	{
		Probe.Type p = Registry.of(Probe.class).get("network");
		if( p == null ) return Data.map();
		Data currentNetworkInfo = Data.map();
		try { currentNetworkInfo = p.report(); } catch(Exception t) { return Data.map(); }
		
		Data network = Data.map();
		
		long past = 0;
		long current = 0;
		
		past = _previousNetworkInfo == null || !_previousNetworkInfo.containsKey("read") ? 0 : _previousNetworkInfo.asLong("read");
		current = currentNetworkInfo == null || !currentNetworkInfo.containsKey("read") ? 0 : currentNetworkInfo.asLong("read");
		network.put("read", increase(past, current));
		
		past = _previousNetworkInfo == null || !_previousNetworkInfo.containsKey("write") ? 0 : _previousNetworkInfo.asLong("write");
		current = currentNetworkInfo == null || !currentNetworkInfo.containsKey("write") ? 0 : currentNetworkInfo.asLong("write");
		network.put("write", increase(past, current));
		
		past = _previousNetworkInfo == null || !_previousNetworkInfo.containsKey("connect") ? 0 : _previousNetworkInfo.asLong("connect");
		current = currentNetworkInfo == null || !currentNetworkInfo.containsKey("connect") ? 0 : currentNetworkInfo.asLong("connect");
		network.put("connect", increase(past, current));
		
		_previousNetworkInfo = currentNetworkInfo;
		return network;
	}
}
