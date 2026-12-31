/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2020 - 2026 Meeds Association contact@meeds.io
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301, USA.
 */
package org.exoplatform.commons.cluster;

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.mockito.AdditionalAnswers;
import org.mockito.stubbing.Answer;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.testing.BaseCommonsTestCase;
import org.exoplatform.component.test.ConfigurationUnit;
import org.exoplatform.component.test.ConfiguredBy;
import org.exoplatform.component.test.ContainerScope;
import org.exoplatform.container.ExoContainer;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.spi.ComponentAdapter;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.concurrent.ConcurrentFIFOExoCache;
import org.exoplatform.settings.cache.CacheSettingServiceImpl;
import org.exoplatform.settings.jpa.JPASettingServiceImpl;

/**
 * Two servers are two instances of the service over the settings store of the
 * test container: the one of the database, the unique keys of which decide between
 * two servers, and not the in memory one of the other tests. The clock and the
 * schedulers are the test's.
 */
@ConfiguredBy({
  @ConfigurationUnit(scope = ContainerScope.ROOT, path = "conf/configuration.xml"),
  @ConfigurationUnit(scope = ContainerScope.PORTAL, path = "conf/portal/configuration.xml"),
  @ConfigurationUnit(scope = ContainerScope.PORTAL, path = "conf/exo.portal.component.settings-configuration-local.xml"),
})
public class StartableClusterServiceTest extends BaseCommonsTestCase {

  private static final Scope   SCOPE = Scope.GLOBAL.id("CLUSTER_SERVICE_CLUSTER_STARTABLE_SERVICE");

  private final AtomicLong     clock = new AtomicLong(Long.MAX_VALUE - Duration.ofMinutes(1).toNanos());

  private final List<Server>   servers = new ArrayList<>();

  private SettingService       settingService;

  private String               key;

  @Override
  public void setUp() throws Exception {
    super.setUp();
    settingService = getService(SettingService.class);
    key = newKey();
  }

  @Override
  protected void tearDown() throws Exception {
    servers.forEach(server -> {
      server.upgrade.working.set(false);
      server.cluster.stop();
    });
    servers.clear();
    ExoContainerContext.setCurrentContainer(container);
    super.tearDown();
  }

  public void testTwoServersStartedTogetherElectOne() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < 200; i++) {
        key = newKey();
        Server first = new Server("node-a");
        Server second = new Server("node-b");

        runTogether(executor, first.cluster::start, second.cluster::start);

        assertEquals("Servers elected at iteration " + i, 1, first.upgrade.starts.get() + second.upgrade.starts.get());
        first.cluster.stop();
        second.cluster.stop();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  public void testTwoServersStartedTogetherOnAnEmptiedPlaceElectOne() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < 100; i++) {
        key = newKey();
        store("");
        Server first = new Server("node-a");
        Server second = new Server("node-b");

        runTogether(executor, first.cluster::start, second.cluster::start);

        assertEquals("Servers elected at iteration " + i, 1, first.upgrade.starts.get() + second.upgrade.starts.get());
        first.cluster.stop();
        second.cluster.stop();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  public void testTwoServersCheckingAnAbandonedPlaceElectOne() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < 100; i++) {
        key = newKey();
        store("node-c|disappeared|1");
        Server first = started("node-a");
        Server second = started("node-b");
        elapse(StartableClusterService.TAKEOVER_DELAY);

        runTogether(executor, first::check, second::check);

        assertEquals("Servers elected at iteration " + i, 1, first.upgrade.starts.get() + second.upgrade.starts.get());
        first.cluster.stop();
        second.cluster.stop();
      }
    } finally {
      executor.shutdownNow();
    }
  }

  public void testServerRenewsItsPlaceFromBeforeTheStartOfTheService() {
    Server server = new Server("node-a");
    server.upgrade.onStart = () -> {
      assertEquals(List.of(30000L), server.renewals.periods);
      String taken = stored();
      server.renewals.run();
      assertEquals(counter(taken) + 1, counter(stored()));
    };

    server.cluster.start();

    assertEquals(1, server.upgrade.starts.get());
    assertTrue(stored().startsWith("node-a|"));
  }

  public void testStoppedServerHandsOverOnlyOnceItsServiceHasStopped() {
    Server holder = started("node-a");
    Server waiting = started("node-b");
    holder.upgrade.working.set(true);
    String held = stored();
    List<String> storedAtTheStop = new ArrayList<>();
    holder.upgrade.onStop = () -> storedAtTheStop.add(stored());

    holder.cluster.stop();

    // The upgrade goes on: the server keeps and renews its place
    // The service is stopped while the server still holds its place
    assertEquals(List.of(held), storedAtTheStop);
    assertEquals(held, stored());
    holder.renewals.run();
    assertTrue(stored().startsWith("node-a|"));
    assertFalse(held.equals(stored()));
    waiting.check();
    assertEquals(0, waiting.upgrade.starts.get());

    holder.upgrade.working.set(false);
    holder.renewals.run();

    assertEquals("", stored());
    assertTrue(holder.renewals.isShutdown());
    waiting.check();
    assertEquals(1, waiting.upgrade.starts.get());
    assertTrue(stored().startsWith("node-b|"));
  }

  public void testStoppedServerEmptiesThePlaceOfAServiceThatHasStopped() {
    Server holder = started("node-a");
    String held = stored();
    List<String> storedAtTheStop = new ArrayList<>();
    holder.upgrade.onStop = () -> storedAtTheStop.add(stored());

    holder.cluster.stop();

    assertEquals(List.of(held), storedAtTheStop);

    assertEquals("", stored());
    assertTrue(holder.renewals.isShutdown());
  }

  public void testServiceWhoseStartRunsHasNotStopped() {
    Server holder = new Server("node-a");
    List<String> storedDuringTheStart = new ArrayList<>();
    holder.upgrade.onStart = () -> {
      holder.cluster.stop();
      storedDuringTheStart.add(stored());
    };

    holder.cluster.start();

    assertTrue(storedDuringTheStart.get(0).startsWith("node-a|"));
    holder.renewals.run();
    assertEquals("", stored());
  }

  public void testServerThatDisappearedIsReplacedAfterTheDelayAndNotBefore() {
    started("node-a");
    Server waiting = started("node-b");

    elapse(StartableClusterService.TAKEOVER_DELAY.minusNanos(1));
    waiting.check();
    assertEquals(0, waiting.upgrade.starts.get());

    elapse(Duration.ofNanos(1));
    waiting.check();
    assertEquals(1, waiting.upgrade.starts.get());
    assertTrue(stored().startsWith("node-b|"));
  }

  public void testSlowServerThatStillRenewsIsNeverReplaced() {
    Server holder = started("node-a");
    Server waiting = started("node-b");

    for (int i = 0; i < 10; i++) {
      elapse(StartableClusterService.TAKEOVER_DELAY.minusSeconds(1));
      holder.renewals.run();
      waiting.check();
    }

    assertEquals(0, waiting.upgrade.starts.get());
    assertTrue(stored().startsWith("node-a|"));
  }

  public void testServerReadsThePlaceFromTheStoreRatherThanFromItsCache() {
    Server holder = new Server("node-a", cachedSettingService());
    Server waiting = new Server("node-b", cachedSettingService());
    holder.cluster.start();
    waiting.cluster.start();

    // The holder renews once, then disappears
    holder.renewals.run();
    elapse(StartableClusterService.TAKEOVER_DELAY);
    waiting.check();
    elapse(StartableClusterService.TAKEOVER_DELAY);
    waiting.check();

    assertEquals(1, waiting.upgrade.starts.get());
    assertTrue(stored().startsWith("node-b|"));
  }

  public void testRestartedServerTakesItsPlaceBackAtOnce() {
    started("node-a");
    String before = stored();

    Server restarted = started("NODE-A");

    assertEquals(1, restarted.upgrade.starts.get());
    assertFalse(before.equals(stored()));
  }

  public void testOwnNameAloneOfAnEarlierVersionIsTakenAtOnce() {
    store("node-a");

    Server server = started("node-a");

    assertEquals(1, server.upgrade.starts.get());
    assertTrue(stored().startsWith("node-a|"));
  }

  public void testEmptyPlaceOfAnEarlierVersionIsTakenAtOnce() {
    store("");

    Server server = started("node-a");

    assertEquals(1, server.upgrade.starts.get());
    assertTrue(stored().startsWith("node-a|"));
  }

  public void testAnotherServerOfAnEarlierVersionIsReplacedAfterFifteenMinutesOnly() {
    store("node-b");
    Server waiting = started("node-a");

    // Checked every 2 minutes, as by default, up to a minute before the delay
    for (int minutes = 2; minutes <= 14; minutes += 2) {
      elapse(Duration.ofMinutes(2));
      waiting.check();
      assertEquals(0, waiting.upgrade.starts.get());
    }
    elapse(Duration.ofMinutes(1).minusNanos(1));
    waiting.check();
    assertEquals(0, waiting.upgrade.starts.get());
    assertEquals("node-b", stored());

    elapse(Duration.ofNanos(1));
    waiting.check();

    assertEquals(Duration.ofMinutes(15), StartableClusterService.EARLIER_VERSION_TAKEOVER_DELAY);
    assertEquals(1, waiting.upgrade.starts.get());
    assertTrue(stored().startsWith("node-a|"));
  }

  public void testServiceTakenByAnotherServerIsStopped() {
    Server holder = started("node-a");
    Server waiting = started("node-b");
    elapse(StartableClusterService.TAKEOVER_DELAY);
    waiting.check();
    String taken = stored();

    holder.renewals.run();

    assertEquals(1, holder.upgrade.stops.get());
    assertEquals(taken, stored());

    // Nothing is renewed, taken nor emptied anymore for it
    holder.renewals.run();
    holder.cluster.checkServices();
    holder.cluster.stop();
    assertEquals(1, holder.upgrade.starts.get());
    assertEquals(taken, stored());
  }

  public void testRenewalStoredButNotAnsweredKeepsTheService() {
    SettingService flaky = mock(SettingService.class,
                                withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(settingService)));
    AtomicBoolean fail = new AtomicBoolean();
    doAnswer(invocation -> {
      boolean replaced = settingService.replace(invocation.getArgument(0),
                                                invocation.getArgument(1),
                                                invocation.getArgument(2),
                                                invocation.getArgument(3),
                                                invocation.getArgument(4));
      if (fail.getAndSet(false)) {
        throw new IllegalStateException("The answer of the database is lost");
      }
      return replaced;
    }).when(flaky).replace(any(), any(), any(), any(), any());
    Server server = new Server("node-a", flaky);
    server.cluster.start();
    fail.set(true);

    server.renewals.run();
    String stored = stored();
    server.renewals.run();

    assertEquals(0, server.upgrade.stops.get());
    assertEquals(counter(stored) + 1, counter(stored()));
    server.renewals.run();
    assertEquals(counter(stored) + 2, counter(stored()));
  }

  public void testRenewalThatFailedIsTriedAgain() {
    SettingService flaky = mock(SettingService.class,
                                withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(settingService)));
    Server server = new Server("node-a", flaky);
    server.cluster.start();
    String taken = stored();
    doAnswer(invocation -> {
      throw new IllegalStateException("The database is unreachable");
    }).when(flaky).replace(any(), any(), any(), any(), any());

    server.renewals.run();
    assertEquals(taken, stored());

    doAnswer(AdditionalAnswers.delegatesTo(settingService)).when(flaky).replace(any(), any(), any(), any(), any());
    server.renewals.run();
    assertEquals(counter(taken) + 1, counter(stored()));
    assertEquals(0, server.upgrade.stops.get());
  }

  public void testErrorOfTheStoreEndsNeitherTheRenewalsNorTheChecks() {
    SettingService flaky = mock(SettingService.class,
                                withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(settingService)));
    Server holder = new Server("node-a", flaky);
    holder.cluster.start();
    Server waiting = new Server("node-b", flaky);
    waiting.cluster.start();
    String taken = stored();
    Answer<Object> broken = invocation -> {
      throw new NoClassDefFoundError("A class is missing");
    };
    doAnswer(broken).when(flaky).replace(any(), any(), any(), any(), any());
    doAnswer(broken).when(flaky).getFromStore(any(), any(), any());

    // Raising would end the schedule of the renewals, or of the checks
    holder.renewals.run();
    waiting.check();

    doAnswer(AdditionalAnswers.delegatesTo(settingService)).when(flaky).replace(any(), any(), any(), any(), any());
    doAnswer(AdditionalAnswers.delegatesTo(settingService)).when(flaky).getFromStore(any(), any(), any());
    holder.renewals.run();
    assertEquals(counter(taken) + 1, counter(stored()));
  }

  public void testReadThatFailedRestartsTheWait() {
    started("node-a");
    SettingService flaky = mock(SettingService.class,
                                withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(settingService)));
    Server waiting = new Server("node-b", flaky);
    waiting.cluster.start();
    doAnswer(invocation -> {
      throw new IllegalStateException("The database is unreachable");
    }).when(flaky).getFromStore(any(), any(), any());
    elapse(Duration.ofMinutes(1));
    waiting.check();
    doAnswer(AdditionalAnswers.delegatesTo(settingService)).when(flaky).getFromStore(any(), any(), any());

    elapse(Duration.ofMinutes(2));
    waiting.check();
    assertEquals(0, waiting.upgrade.starts.get());

    elapse(StartableClusterService.TAKEOVER_DELAY);
    waiting.check();
    assertEquals(1, waiting.upgrade.starts.get());
  }

  public void testPauseBetweenTwoReadsRestartsTheWait() {
    started("node-a");
    Server waiting = started("node-b");

    // Longer than two check periods: the waiting server was suspended
    elapse(Duration.ofMinutes(6));
    waiting.check();
    assertEquals(0, waiting.upgrade.starts.get());

    elapse(StartableClusterService.TAKEOVER_DELAY);
    waiting.check();
    assertEquals(1, waiting.upgrade.starts.get());
  }

  public void testStopThatComesBeforeTheStartGivesThePlaceBack() {
    Server server = new Server("node-a");
    server.renewals.onSchedule = server.cluster::stop;
    // A service that still works isn't released by the stop: only the start can
    // give the place back
    server.upgrade.working.set(true);

    server.cluster.start();

    assertEquals(1, server.upgrade.stops.get());
    assertEquals(0, server.upgrade.starts.get());
    assertEquals("", stored());
    assertTrue(server.renewals.isShutdown());
    assertTrue(server.checks.periods.isEmpty());
  }

  public void testServiceWhoseStartFailedIsTakenByAnotherServer() {
    Server failed = new Server("node-a");
    Server waiting = new Server("node-b");
    failed.upgrade.onStart = () -> {
      waiting.cluster.start();
      throw new StackOverflowError("A synchronous upgrade failed");
    };

    assertThrows(StackOverflowError.class, failed.cluster::start);

    assertEquals(1, failed.upgrade.stops.get());
    assertEquals("", stored());
    waiting.check();
    assertEquals(1, waiting.upgrade.starts.get());
    assertTrue(stored().startsWith("node-b|"));
    failed.renewals.run();
    assertTrue(stored().startsWith("node-b|"));
  }

  public void testPlaceOfAServiceWhoseStartFailedIsKeptUntilItHasStopped() {
    Server failed = new Server("node-a");
    failed.upgrade.working.set(true);
    failed.upgrade.onStart = () -> {
      throw new IllegalStateException("The service can't start");
    };

    assertThrows(IllegalStateException.class, failed.cluster::start);

    assertEquals(1, failed.upgrade.stops.get());
    failed.renewals.run();
    assertTrue(stored().startsWith("node-a|"));

    failed.upgrade.working.set(false);
    failed.renewals.run();

    assertEquals("", stored());
  }

  public void testPlaceIsKeptUntilTheStopOfItsServiceReturns() {
    Server holder = started("node-a");
    List<String> storedDuringTheStop = new ArrayList<>();
    holder.upgrade.onStop = () -> {
      holder.renewals.run();
      storedDuringTheStop.add(stored());
      throw new IllegalStateException("The service can't be stopped");
    };

    holder.cluster.stop();

    assertTrue(storedDuringTheStop.get(0).startsWith("node-a|"));
    assertEquals(1, holder.upgrade.stops.get());
    assertTrue(stored().startsWith("node-a|"));
    String kept = stored();
    holder.renewals.run();
    assertEquals(counter(kept) + 1, counter(stored()));
  }

  public void testRenewalThatCouldNotBeScheduledIsScheduledAgain() {
    started("node-a");
    Server waiting = started("node-b");
    AtomicBoolean refused = new AtomicBoolean();
    waiting.renewals.onSchedule = () -> {
      if (!refused.getAndSet(true)) {
        throw new OutOfMemoryError("unable to create native thread");
      }
    };
    elapse(StartableClusterService.TAKEOVER_DELAY);

    waiting.check();
    assertEquals(0, waiting.upgrade.starts.get());
    waiting.check();

    assertEquals(1, waiting.upgrade.starts.get());
    assertEquals(List.of(30000L, 30000L), waiting.renewals.periods);
  }

  public void testStopGivesBackAtOnceThePlaceThatCouldNotBeRenewed() {
    started("node-a");
    Server waiting = started("node-b");
    waiting.renewals.onSchedule = () -> {
      throw new OutOfMemoryError("unable to create native thread");
    };
    elapse(StartableClusterService.TAKEOVER_DELAY);
    waiting.check();
    assertTrue(stored().startsWith("node-b|"));

    waiting.cluster.stop();

    assertEquals("", stored());
  }

  public void testShortCheckPeriodStillTakesOverAfterTheDelay() throws Exception {
    started("node-a");
    Server waiting = new Server("node-b");
    Field checkPeriod = StartableClusterService.class.getDeclaredField("checkPeriod");
    checkPeriod.setAccessible(true);
    checkPeriod.set(waiting.cluster, 1000L);
    waiting.cluster.start();

    // Reads 20 seconds apart, far more than two periods of 1 second
    for (int seconds = 20; seconds < 120; seconds += 20) {
      elapse(Duration.ofSeconds(20));
      waiting.check();
      assertEquals(0, waiting.upgrade.starts.get());
    }
    elapse(Duration.ofSeconds(20));
    waiting.check();

    assertEquals(1, waiting.upgrade.starts.get());
  }

  public void testErrorOfTheStoreStopsNeitherTheStartupNorTheStop() {
    SettingService flaky = mock(SettingService.class,
                                withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(settingService)));
    Answer<Object> broken = invocation -> {
      throw new NoClassDefFoundError("A class is missing");
    };

    // The read of a take, at the startup
    doAnswer(broken).when(flaky).getFromStore(any(), any(), any());
    Server unread = new Server("node-a", flaky);
    unread.cluster.start();
    assertEquals(0, unread.upgrade.starts.get());
    doAnswer(AdditionalAnswers.delegatesTo(settingService)).when(flaky).getFromStore(any(), any(), any());

    // The write that empties a place, at the stop
    Server holder = new Server("node-b", flaky);
    holder.cluster.start();
    doAnswer(broken).when(flaky).replace(any(), any(), any(), any(), any());
    holder.cluster.stop();

    // The write that gives back a place, at the startup
    key = newKey();
    Server stopped = new Server("node-c", flaky);
    stopped.renewals.onSchedule = stopped.cluster::stop;
    stopped.cluster.start();

    assertEquals(0, stopped.upgrade.starts.get());
    doAnswer(AdditionalAnswers.delegatesTo(settingService)).when(flaky).replace(any(), any(), any(), any(), any());
  }

  public void testShutdownHookStopsTheServicesHeldBeforeEmptyingTheirPlaces() {
    Server holder = started("node-a");
    holder.upgrade.working.set(true);

    holder.cluster.releaseOnShutdown();
    assertEquals(1, holder.upgrade.stops.get());
    assertTrue(stored().startsWith("node-a|"));

    holder.upgrade.working.set(false);
    holder.cluster.releaseOnShutdown();
    assertEquals("", stored());
  }

  public void testSingleServerStartsTheServiceAndStoresNothing() {
    Server server = new Server("node-a", settingService, false);

    server.cluster.start();
    server.cluster.stop();

    assertEquals(1, server.upgrade.starts.get());
    assertEquals(1, server.upgrade.stops.get());
    assertNull(settingService.getFromStore(Context.GLOBAL, SCOPE, key));
    assertTrue(server.renewals.periods.isEmpty());
    assertTrue(server.checks.periods.isEmpty());
  }

  private void runTogether(ExecutorService executor, Runnable... actions) throws Exception {
    CyclicBarrier together = new CyclicBarrier(actions.length);
    List<Future<Void>> runs = new ArrayList<>();
    for (Runnable action : actions) {
      runs.add(executor.submit(() -> {
        ExoContainerContext.setCurrentContainer(container);
        together.await(10, TimeUnit.SECONDS);
        action.run();
        return null;
      }));
    }
    for (Future<Void> run : runs) {
      run.get(30, TimeUnit.SECONDS);
    }
  }

  /** The setting service of a node, with a cache of its own */
  private SettingService cachedSettingService() {
    CacheService cacheService = mock(CacheService.class);
    doReturn(new ConcurrentFIFOExoCache<>("commons.SettingService", 10)).when(cacheService).getCacheInstance(anyString());
    return new CacheSettingServiceImpl(getService(JPASettingServiceImpl.class), cacheService);
  }

  private Server started(String nodeName) {
    Server server = new Server(nodeName);
    server.cluster.start();
    return server;
  }

  private void elapse(Duration duration) {
    clock.addAndGet(duration.toNanos());
  }

  private String newKey() {
    return "service-" + UUID.randomUUID();
  }

  private String stored() {
    SettingValue<?> value = settingService.getFromStore(Context.GLOBAL, SCOPE, key);
    return value == null ? null : (String) value.getValue();
  }

  private void store(String value) {
    settingService.set(Context.GLOBAL, SCOPE, key, SettingValue.create(value));
  }

  private long counter(String place) {
    return Long.parseLong(place.substring(place.lastIndexOf('|') + 1));
  }

  private final class Server {
    private final Upgrade                 upgrade  = new Upgrade();

    private final ManualScheduler         checks   = new ManualScheduler();

    private final ManualScheduler         renewals = new ManualScheduler();

    private final StartableClusterService cluster;

    private Server(String nodeName) {
      this(nodeName, settingService);
    }

    private Server(String nodeName, SettingService settings) {
      this(nodeName, settings, true);
    }

    @SuppressWarnings("unchecked")
    private Server(String nodeName, SettingService settings, boolean clusterEnabled) {
      ExoContainer serverContainer = mock(ExoContainer.class,
                                          withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(container)));
      ComponentAdapter<StartableClusterAware> adapter = mock(ComponentAdapter.class);
      doReturn(key).when(adapter).getComponentKey();
      doReturn(List.of(adapter)).when(serverContainer).getComponentAdaptersOfType(StartableClusterAware.class);
      doReturn(upgrade).when(serverContainer).getComponentInstance(key);
      cluster = new StartableClusterService(serverContainer,
                                            settings,
                                            nodeName,
                                            clusterEnabled,
                                            clock::get,
                                            checks,
                                            renewals);
      servers.add(this);
    }

    private void check() {
      checks.run();
    }
  }

  private static final class Upgrade implements StartableClusterAware {
    private final AtomicInteger starts  = new AtomicInteger();

    private final AtomicInteger stops   = new AtomicInteger();

    private final AtomicBoolean working = new AtomicBoolean();

    private Runnable            onStart = () -> {
                                        };

    private Runnable            onStop  = () -> {
                                        };

    @Override
    public void start() {
      starts.incrementAndGet();
      onStart.run();
    }

    @Override
    public boolean isDone() {
      return false;
    }

    @Override
    public void stop() {
      stops.incrementAndGet();
      onStop.run();
    }

    @Override
    public boolean isStopped() {
      return !working.get();
    }
  }

  /** Runs what is scheduled when the test asks for it */
  private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
    private final List<Runnable> tasks      = new ArrayList<>();

    private final List<Long>     periods    = new ArrayList<>();

    private Runnable             onSchedule = () -> {
                                            };

    private ManualScheduler() {
      super(1);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
      tasks.add(command);
      periods.add(unit.toMillis(delay));
      onSchedule.run();
      return mock(ScheduledFuture.class);
    }

    private void run() {
      if (!isShutdown()) {
        List.copyOf(tasks).forEach(Runnable::run);
      }
    }
  }
}
