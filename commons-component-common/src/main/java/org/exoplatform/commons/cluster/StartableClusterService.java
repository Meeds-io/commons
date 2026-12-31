/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2020 - 2025 Meeds Association contact@meeds.io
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.picocontainer.Startable;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.cluster.model.Watch;
import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.container.ExoContainer;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.component.RequestLifeCycle;
import org.exoplatform.container.spi.ComponentAdapter;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

/**
 * This service allow to running a specific service (implements
 * StartableClusterAware interface) on one cluster node.
 * <p>
 * The setting of a service holds the place of the server that runs it, written
 * as {@code <node name>|<id of the run>|<counter>}. A server takes the place by
 * an atomic write of the setting store and, while it holds the service, renews
 * it by a conditional write. A place that no renewal changed for 2 minutes, as
 * measured by the clock of the waiting server, is the one of a server that
 * disappeared. The wait starts again after a failed read, and when more than two
 * check periods, and more than 30 seconds, passed between two reads. An earlier
 * version writes the node name alone and never renews it: it is waited for 15
 * minutes.
 * <p>
 * A node name belongs to one server process at a time: the former process has
 * ended before the new one starts. So a server takes at once the place that
 * carries its own name.
 * <p>
 * A server whose place another one took stops the service, whose work under way
 * goes to its end, and doesn't take it again: it is to be restarted. A server
 * that can't renew its place for longer than the takeover delay, the database
 * being unreachable, can lose it while an upgrade it started still runs.
 * <p>
 * A server whose start of a service failed stops it, frees its place once it has
 * stopped, and doesn't take it again. A portal that fails to start after the
 * service did leaves the server holding the place: it is to be stopped or
 * restarted.
 * <p>
 * The startup thread starts the services, the check thread takes and starts
 * those that another server held, the renewal thread renews the places and
 * empties those of the stopped services, and a shutdown hook does the same when
 * the JVM ends. The places held, the services whose start is running or whose
 * stop returned, the places watched and the stop flag are read and written while
 * holding the lock of this object. No service is started while holding it.
 */
public class StartableClusterService implements Startable {

  static final Duration                              RENEWAL_PERIOD                     = Duration.ofSeconds(30);

  static final Duration                              TAKEOVER_DELAY                     = Duration.ofMinutes(2);

  /** Longer, as a running server of an earlier version does not renew its place */
  static final Duration                              EARLIER_VERSION_TAKEOVER_DELAY     = Duration.ofMinutes(15);

  private static final Log                           LOG                                =
                                                        ExoLogger.getLogger(StartableClusterService.class);

  private static final String                        CLUSTER_NODE_NAME                  = "exo.cluster.node.name";

  private static final String                        CLUSTER_CHECK_PERIOD               = "exo.cluster.startable.check.period";

  private static final String                        CLUSTER_SERVICE_SETTING_GLOBAL_KEY = "CLUSTER_SERVICE_CLUSTER_STARTABLE_SERVICE";

  private static final Pattern                       PLACE                              =
                                                           Pattern.compile("(.*)\\|([^|]+)\\|(\\d+)");

  private final ExoContainer                         container;

  private final SettingService                       settingService;

  private final String                               nodeName;

  private final boolean                              clusterEnabled;

  private final LongSupplier                         nanoClock;

  private final ScheduledExecutorService             checkScheduler;

  private final ScheduledExecutorService             renewalScheduler;

  private final String                               runId                              = UUID.randomUUID().toString();

  /** Every cluster aware service, true once this server has started it */
  private final Map<Object, Boolean>                 services                           = new HashMap<>();

  /** The value that this server stored for each service it holds */
  private final Map<Object, String>                  places                             = new HashMap<>();

  /** The services held whose start is running */
  private final Set<Object>                          starting                           = new HashSet<>();

  /** The services whose stop() returned */
  private final Set<Object>                          stoppedServices                    = new HashSet<>();

  /** The places of other servers that this one waits for */
  private final Map<Object, Watch>                   watched                            = new HashMap<>();

  /**
   * Registers shutdown hook.
   */
  private final Thread                               hook                               =
                                                          new Thread(this::releaseOnShutdown, "CLUSTER AWARE shutdown");

  /***
   * Check service period
   */
  private long                                       checkPeriod                        = 120000;

  private boolean                                    renewing;

  private boolean                                    stopping;

  public StartableClusterService(InitParams initParams, ExoContainerContext containerContext, SettingService settingService) {
    this(containerContext.getContainer(),
         settingService,
         PropertyManager.getProperty(CLUSTER_NODE_NAME),
         isClusterProfile(),
         System::nanoTime,
         daemonScheduler("CLUSTER AWARE Timer"),
         daemonScheduler("CLUSTER AWARE Renewal"));
    if (initParams.getValueParam(CLUSTER_CHECK_PERIOD) != null) {
      this.checkPeriod = Long.parseLong(initParams.getValueParam(CLUSTER_CHECK_PERIOD).getValue());
    }
    if (clusterEnabled && (nodeName == null || nodeName.isEmpty())) {
      LOG.error("Cluster node name cannot be empty, exo.cluster.node.name should be configured");
      throw new IllegalArgumentException("Cluster node name cannot be empty");
    }
  }

  StartableClusterService(ExoContainer container,
                          SettingService settingService,
                          String nodeName,
                          boolean clusterEnabled,
                          LongSupplier nanoClock,
                          ScheduledExecutorService checkScheduler,
                          ScheduledExecutorService renewalScheduler) {
    this.container = container;
    this.settingService = settingService;
    this.nodeName = nodeName;
    this.clusterEnabled = clusterEnabled;
    this.nanoClock = nanoClock;
    this.checkScheduler = checkScheduler;
    this.renewalScheduler = renewalScheduler;
  }

  @Override
  public void start() {
    /**Select all service implement StartableClusterAware**/
    for (ComponentAdapter<?> componentAdapter : container.getComponentAdaptersOfType(StartableClusterAware.class)) {
      if (componentAdapter != null) {
        Object key = componentAdapter.getComponentKey();
        StartableClusterAware service = getService(key);
        services.put(key, false);
        /**Start the service if is not done and is not yet started**/
        if (!service.isDone()) {
          if (!clusterEnabled) {
            service.start();
            services.put(key, true);
          } else if (takePlace(key)) {
            startHeldService(key, service);
          }
        }
      }
    }
    /** Unregister node name , If  System.exit() is called before Thread migration is done.**/
    ExoContainerContext.setCurrentContainer(container);
    Runtime.getRuntime().addShutdownHook(hook);
    scheduleChecks();
  }

  /**
   * Stops the services, then empties the places of those whose stop() returned
   * and that have stopped all their work. The place of another service is
   * renewed until it has, or until the JVM ends.
   */
  @Override
  public void stop() {
    markStopping();
    for (ComponentAdapter<?> componentAdapter : container.getComponentAdaptersOfType(StartableClusterAware.class)) {
      if (componentAdapter != null) {
        stopService(componentAdapter.getComponentKey());
      }
    }
    releaseStoppedServices();
  }

  //***** Internal Methods *****//

  /**
   * Registers the check task when this server didn't start a service, unless it
   * is stopping: under the lock that marks the stop, which the shutdown hook can
   * do at any time
   */
  private synchronized void scheduleChecks() {
    if (clusterEnabled && !stopping && services.containsValue(false) && !checkAllIsDone()) {
      checkScheduler.scheduleWithFixedDelay(this::checkServices, 0, checkPeriod, TimeUnit.MILLISECONDS);
    }
  }

  /**
   * Takes and starts the services that this server has not started yet.
   */
  void checkServices() {
    ExoContainerContext.setCurrentContainer(container);
    try {
      //If all cluster aware services are done, no check is needed anymore
      if (checkAllIsDone()) {
        checkScheduler.shutdown();
      }
      for (Object key : services.keySet()) {
        if (services.get(key)) {
          continue; //This services is already started by current node
        }
        StartableClusterAware service = getService(key);
        if (!service.isDone() && takePlace(key)) {
          startHeldService(key, service);
        }
      }
    } catch (Throwable e) { // NOSONAR an Error would end the checks
      LOG.error("Error while starting a cluster aware service", e);
    }
  }

  /**
   * Renews the place of each service held. A service that another server took
   * is stopped, and its place is not renewed anymore. The place of a service
   * that this server stopped, at its own stop or after a failed start, is
   * emptied instead once the service has stopped.
   */
  void renewPlaces() {
    ExoContainerContext.setCurrentContainer(container);
    List<Object> lost = new ArrayList<>();
    synchronized (this) {
      for (Object key : new ArrayList<>(places.keySet())) {
        try {
          if (hasStopped(key)) {
            emptyPlace(key);
          } else if (!inRequest(() -> writePlace(key, last -> placeValue(counter(last) + 1)))) {
            places.remove(key);
            lost.add(key);
          }
        } catch (Throwable e) { // NOSONAR an Error would end the renewals
          LOG.error("Unable to write the place of service {}, it will be tried again", key, e);
        }
      }
      shutdownRenewalsWhenReleased();
    }
    for (Object key : lost) {
      // Stopped first: nothing would stop it later if the log line failed
      stopService(key);
      LOG.error("Service {} was taken by another server while server {} was running it: no further work of it starts here,"
          + " the work under way goes to its end. Restart this server, which doesn't take the service again",
                key,
                nodeName);
    }
  }

  /**
   * Takes the place of a service for this run: a free one, the one this server
   * held before it was restarted, or the one of a server that disappeared.
   */
  private synchronized boolean takePlace(Object key) {
    if (stopping) {
      return false;
    }
    try {
      if (!inRequest(() -> tryTakePlace(key))) {
        return false;
      }
    } catch (Throwable e) { // NOSONAR the other services are still taken
      LOG.error("Unable to get service setting {} ", key, e);
      // Nothing is known of the place since the last read: the wait starts again
      watched.remove(key);
      return false;
    }
    if (!renewing) {
      long period = RENEWAL_PERIOD.toMillis();
      renewalScheduler.scheduleWithFixedDelay(this::renewPlaces, period, period, TimeUnit.MILLISECONDS);
      // Only once scheduled: a refused thread is asked again at the next take
      renewing = true;
    }
    // Last: nothing that fails above leaves the service marked as starting
    starting.add(key);
    return true;
  }

  private boolean tryTakePlace(Object key) {
    String stored = readPlace(key);
    String place = placeValue(1);
    boolean taken;
    if (stored == null) {
      taken = settingService.setIfAbsent(Context.GLOBAL, scope(), key.toString(), SettingValue.create(place));
    } else if (stored.isEmpty() || nodeName.equalsIgnoreCase(serverName(stored))) {
      taken = replacePlace(key, stored, place);
    } else {
      taken = isAbandoned(key, stored) && replacePlace(key, stored, place);
      if (taken) {
        LOG.info("Server {} takes over service {} from server {}, which did not renew its place",
                 nodeName,
                 key,
                 serverName(stored));
      }
    }
    if (taken) {
      places.put(key, place);
      watched.remove(key);
    }
    return taken;
  }

  /**
   * Whether the server that holds a place is gone: the stored value has not
   * changed for long enough, as measured by the clock of this server.
   */
  private boolean isAbandoned(Object key, String stored) {
    long now = nanoClock.getAsLong();
    boolean earlierVersion = !PLACE.matcher(stored).matches();
    Watch seen = watched.get(key);
    // A server that was suspended did not watch the place while it was
    if (seen == null || !seen.value().equals(stored)
        || now - seen.read() > TimeUnit.MILLISECONDS.toNanos(Math.max(2 * checkPeriod, RENEWAL_PERIOD.toMillis()))) {
      watched.put(key, new Watch(stored, now, now));
      if (earlierVersion) {
        LOG.warn("Service {} is held by server {}, whose version does not renew its place: it is taken over after {} minutes without change",
                 key,
                 stored,
                 EARLIER_VERSION_TAKEOVER_DELAY.toMinutes());
      }
      return false;
    }
    watched.put(key, new Watch(stored, seen.since(), now));
    Duration delay = earlierVersion ? EARLIER_VERSION_TAKEOVER_DELAY : TAKEOVER_DELAY;
    return now - seen.since() >= delay.toNanos();
  }

  private void startHeldService(Object key, StartableClusterAware service) {
    if (giveBackIfStopping(key)) {
      return;
    }
    LOG.info("Start service {} on node {} mode cluster aware ", key, nodeName);
    services.put(key, true);
    boolean started = false;
    try {
      service.start();
      started = true;
    } finally {
      synchronized (this) {
        starting.remove(key);
      }
      if (!started) {
        // Its work isn't done here: once it has stopped, another server takes it
        stopService(key);
        releaseStoppedServices();
      }
    }
  }

  /**
   * Once this server is stopping, frees the place taken for a service instead of
   * starting it.
   */
  private synchronized boolean giveBackIfStopping(Object key) {
    if (!stopping) {
      return false;
    }
    starting.remove(key);
    try {
      emptyPlace(key);
    } catch (Throwable e) { // NOSONAR the startup goes on
      LOG.warn("Unable to empty the place of service {}, it will be tried again", key, e);
    }
    shutdownRenewalsWhenReleased();
    return true;
  }

  private synchronized void markStopping() {
    stopping = true;
    checkScheduler.shutdown();
  }

  private synchronized void releaseStoppedServices() {
    ExoContainerContext.setCurrentContainer(container);
    for (Object key : new ArrayList<>(places.keySet())) {
      try {
        if (hasStopped(key)) {
          emptyPlace(key);
        }
      } catch (Throwable e) { // NOSONAR the other places are still emptied
        LOG.warn("Unable to empty the place of service {}, it will be tried again", key, e);
      }
    }
    shutdownRenewalsWhenReleased();
  }

  /** Run by the shutdown hook: the JVM may end before the container stops */
  void releaseOnShutdown() {
    ExoContainerContext.setCurrentContainer(container);
    markStopping();
    List<Object> held;
    synchronized (this) {
      held = new ArrayList<>(places.keySet());
    }
    held.forEach(this::stopService);
    releaseStoppedServices();
  }

  /**
   * A service whose stop() did not return, or whose start is running, has not
   * stopped, whatever it answers
   */
  private boolean hasStopped(Object key) {
    return stoppedServices.contains(key) && !starting.contains(key) && getService(key).isStopped();
  }

  private void emptyPlace(Object key) {
    // Answers false when another server took the place: nothing is left to empty
    inRequest(() -> writePlace(key, last -> ""));
    places.remove(key);
  }

  private void shutdownRenewalsWhenReleased() {
    if (stopping && places.isEmpty()) {
      renewalScheduler.shutdown();
    }
  }

  /**
   * Replaces the value that this server stored for a service. A write that was
   * stored but not answered leaves an older value in memory: a stored value of
   * this run is then the one to replace.
   *
   * @return false when another server holds the service
   */
  private boolean writePlace(Object key, UnaryOperator<String> next) {
    String last = places.get(key);
    String value = next.apply(last);
    boolean written = replacePlace(key, last, value);
    if (!written) {
      String stored = readPlace(key);
      if (isOfThisRun(stored)) {
        value = next.apply(stored);
        written = replacePlace(key, stored, value);
      }
    }
    if (written) {
      places.put(key, value);
    }
    return written;
  }

  private String readPlace(Object key) {
    SettingValue<?> value = settingService.getFromStore(Context.GLOBAL, scope(), key.toString());
    return value == null ? null : (String) value.getValue();
  }

  private boolean replacePlace(Object key, String expected, String value) {
    return settingService.replace(Context.GLOBAL,
                                  scope(),
                                  key.toString(),
                                  SettingValue.create(expected),
                                  SettingValue.create(value));
  }

  private boolean inRequest(BooleanSupplier action) {
    RequestLifeCycle.begin(container);
    try {
      return action.getAsBoolean();
    } finally {
      RequestLifeCycle.end();
    }
  }

  private String placeValue(long counter) {
    return nodeName + "|" + runId + "|" + counter;
  }

  private boolean isOfThisRun(String value) {
    if (value == null) {
      return false;
    }
    Matcher matcher = PLACE.matcher(value);
    return matcher.matches() && runId.equals(matcher.group(2));
  }

  private StartableClusterAware getService(Object key) {
    return (StartableClusterAware) container.getComponentInstance(key);
  }

  private void stopService(Object key) {
    try {
      getService(key).stop();
      synchronized (this) {
        stoppedServices.add(key);
      }
    } catch (Throwable e) { // NOSONAR the other services and the renewals go on
      LOG.error("Error while stopping service {}", key, e);
    }
  }

  /**
   * Check if all cluster aware services is done
   */
  private boolean checkAllIsDone() {
    for (Object key : services.keySet()) {
      if (!getService(key).isDone()) {
        return false;
      }
    }
    return true;
  }

  private static Scope scope() {
    return Scope.GLOBAL.id(CLUSTER_SERVICE_SETTING_GLOBAL_KEY);
  }

  private static String serverName(String value) {
    Matcher matcher = PLACE.matcher(value);
    return matcher.matches() ? matcher.group(1) : value;
  }

  private static long counter(String value) {
    Matcher matcher = PLACE.matcher(value);
    return matcher.matches() ? Long.parseLong(matcher.group(3)) : 0;
  }

  private static boolean isClusterProfile() {
    String profiles = PropertyManager.getProperty(PropertyManager.RUNTIME_PROFILES);
    return profiles != null && profiles.contains("cluster");
  }

  private static ScheduledExecutorService daemonScheduler(String name) {
    return Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    });
  }
}
