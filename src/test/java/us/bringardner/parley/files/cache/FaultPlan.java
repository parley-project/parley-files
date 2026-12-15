/**
 * <PRE>
 *
 * Copyright Tony Bringardner 2026 <A href="http://bringardner.com/tony">Tony Bringardner</A>
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       <A href="http://www.apache.org/licenses/LICENSE-2.0">http://www.apache.org/licenses/LICENSE-2.0</A>
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *  </PRE>
 *
 *	@author Tony Bringardner
 */
package us.bringardner.parley.files.cache;

import java.io.IOException;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What a {@link FaultyFileSource} does to the operations made on it: counts them, slows them, and fails them on
 * demand. A failure is thrown before the operation starts, so a failed operation changes nothing, except a
 * stream, which can also be made to fail after a number of bytes have been written.
 * <p>
 * The operation names are: read, write, list, stat, create, delete, mkdir, rename, random.
 * </p>
 */
public class FaultPlan {

	/** the start of the message of every failure this plan makes */
	public static final String INJECTED = "injected fault";

	private final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
	private final Map<String, AtomicInteger> failNext = new ConcurrentHashMap<>();
	private final Random random;
	private volatile boolean failAll;
	private volatile double failRate;
	private volatile boolean suspended;
	private volatile long latencyMillis;
	private volatile long failWritesAfterBytes = -1;

	public FaultPlan() {
		this(0);
	}

	/** @param seed the seed for the random failures of {@link #setFailRate(double)} */
	public FaultPlan(long seed) {
		this.random = new Random(seed);
	}

	/** @return whether e, or what caused it, was made by a plan */
	public static boolean isInjected(Throwable e) {
		for(Throwable t = e; t != null; t = t.getCause()) {
			if( t.getMessage() != null && t.getMessage().startsWith(INJECTED) ) {
				return true;
			}
			if( t.getCause() == t ) {
				break;
			}
		}
		return false;
	}

	/** every operation fails while this is on */
	public FaultPlan setFailAll(boolean on) {
		failAll = on;
		return this;
	}

	/** the next n operations named op fail */
	public FaultPlan failNext(String op, int n) {
		failNext.put(op, new AtomicInteger(n));
		return this;
	}

	/** each operation fails with this probability (0 to 1), by this plan's seeded random */
	public FaultPlan setFailRate(double rate) {
		failRate = rate;
		return this;
	}

	/** each operation takes at least this long */
	public FaultPlan setLatencyMillis(long millis) {
		latencyMillis = millis;
		return this;
	}

	/** a stream opened for writing fails once it has been given this many bytes; negative for never */
	public FaultPlan setFailWritesAfterBytes(long bytes) {
		failWritesAfterBytes = bytes;
		return this;
	}

	/** while suspended nothing fails and nothing is slowed (operations are still counted) */
	public FaultPlan setSuspended(boolean on) {
		suspended = on;
		return this;
	}

	/** @return how many times the operation was made */
	public long count(String op) {
		AtomicLong n = counts.get(op);
		return n == null ? 0 : n.get();
	}

	/** @return how many operations of any kind were made */
	public long total() {
		long ret = 0;
		for(AtomicLong n : counts.values()) {
			ret += n.get();
		}
		return ret;
	}

	public void resetCounts() {
		counts.clear();
	}

	long failWritesAfterBytes() {
		return suspended ? -1 : failWritesAfterBytes;
	}

	/** called by the file before it does the operation */
	void before(String op) throws IOException {
		counts.computeIfAbsent(op, k -> new AtomicLong()).incrementAndGet();
		if( suspended ) {
			return;
		}
		long latency = latencyMillis;
		if( latency > 0 ) {
			try {
				Thread.sleep(latency);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new java.io.InterruptedIOException(INJECTED+": interrupted in "+op);
			}
		}
		if( failAll ) {
			throw new IOException(INJECTED+": "+op);
		}
		AtomicInteger n = failNext.get(op);
		if( n != null && n.get() > 0 && n.decrementAndGet() >= 0 ) {
			throw new IOException(INJECTED+": "+op);
		}
		double rate = failRate;
		if( rate > 0 ) {
			boolean fail;
			synchronized (random) {
				fail = random.nextDouble() < rate;
			}
			if( fail ) {
				throw new IOException(INJECTED+": "+op);
			}
		}
	}
}
