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
package org.exoplatform.commons.upgrade;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.invocation.InvocationOnMock;
import org.slf4j.LoggerFactory;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.info.MissingProductInformationException;
import org.exoplatform.commons.info.ProductInformations;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.RootContainer.PortalContainerPostInitTask;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

public class UpgradeProductServiceStopTest {

  private final PortalContainer     portalContainer     = mock(PortalContainer.class);

  private final ProductInformations productInformations = mock(ProductInformations.class);

  private final SettingService      settings            = mock(SettingService.class);

  /** What the settings store holds, by plugin name */
  private final Map<String, String> records             = new ConcurrentHashMap<>();

  private UpgradeProductService     service;

  @Before
  public void setUp() throws Exception {
    when(productInformations.getVersion(anyString())).thenReturn("1");
    doAnswer(invocation -> {
      records.put(pluginName(invocation), invocation.<SettingValue<String>> getArgument(3).getValue());
      return null;
    }).when(settings).set(any(), any(), anyString(), any());
    when(settings.get(any(), any(), anyString())).thenAnswer(this::record);
    service = newService();
  }

  /**
   * The asynchronous upgrades go on after the stop: the service has stopped once
   * they ended.
   */
  @Test
  public void hasStoppedOnlyOnceItsAsynchronousUpgradesEnded() throws Exception {
    when(portalContainer.isStarted()).thenReturn(true);
    UpgradeProductPlugin plugin = plugin("running", true);
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch end = new CountDownLatch(1);
    doAnswer(invocation -> {
      running.countDown();
      end.await(10, TimeUnit.SECONDS);
      return null;
    }).when(plugin).processUpgrade(any(), any());
    service.addUpgradePlugin(plugin);
    service.start();
    assertTrue(running.await(10, TimeUnit.SECONDS));
    assertFalse(service.isStopped());

    service.stop();
    assertFalse(service.isStopped());

    end.countDown();
    assertTrue(((ExecutorService) executorField().get(service)).awaitTermination(10, TimeUnit.SECONDS));
    assertTrue(service.isStopped());
    verify(productInformations).storeProductInformation(any());
  }

  /**
   * The upgrades that are left once the service is stopped aren't run, and the
   * product information isn't stored, as they are still to be run.
   */
  @Test
  public void runsNoFurtherUpgradeOnceStopped() {
    UpgradeProductPlugin first = plugin("first", false);
    UpgradeProductPlugin second = plugin("second", false);
    doAnswer(invocation -> {
      service.stop();
      return null;
    }).when(first).processUpgrade(any(), any());
    service.addUpgradePlugin(first);
    service.addUpgradePlugin(second);

    service.start();

    verify(first).processUpgrade(any(), any());
    verify(second, never()).shouldProceedToUpgrade(any(), any(), any());
    verify(second, never()).processUpgrade(any(), any());
    verify(productInformations, never()).storeProductInformation(any());
  }

  /**
   * On a first run, the running version is stored before the upgrades: the log
   * says that those not reached may not be run later.
   */
  @Test
  public void saysThatTheUpgradesNotReachedOnAFirstRunMayNotBeRunLater() {
    when(productInformations.isFirstRun()).thenReturn(true);
    ValueParam proceedOnFirstRun = new ValueParam();
    proceedOnFirstRun.setName("proceedUpgradeWhenFirstRun");
    proceedOnFirstRun.setValue("true");
    InitParams params = new InitParams();
    params.addParam(proceedOnFirstRun);
    UpgradeProductService firstRun = new UpgradeProductService(portalContainer, productInformations, settings, params);
    UpgradeProductPlugin first = plugin("first", false);
    doAnswer(invocation -> {
      firstRun.stop();
      return null;
    }).when(first).processUpgrade(any(), any());
    firstRun.addUpgradePlugin(first);
    firstRun.addUpgradePlugin(plugin("second", false));
    ListAppender<ILoggingEvent> logged = new ListAppender<>();
    logged.start();
    Logger logger = (Logger) LoggerFactory.getLogger(UpgradeProductService.class);
    logger.addAppender(logged);

    try {
      firstRun.start();
    } finally {
      logger.detachAppender(logged);
    }

    assertTrue(logged.list.stream().anyMatch(event -> event.getFormattedMessage().contains("may not be run later")));
    assertFalse(logged.list.stream().anyMatch(event -> event.getFormattedMessage().contains("run at a next startup")));
  }

  @Test
  public void runsNoUpgradeStoppedWhileItWasPrepared() {
    UpgradeProductPlugin plugin = plugin("prepared", false);
    when(plugin.shouldProceedToUpgrade(any(), any(), any())).thenAnswer(invocation -> {
      service.stop();
      return true;
    });
    service.addUpgradePlugin(plugin);

    service.start();

    verify(plugin, never()).processUpgrade(any(), any());
    verify(settings, never()).set(any(), any(), anyString(), any());
    verify(productInformations, never()).storeProductInformation(any());
  }

  @Test
  public void runsNoUpgradeStoppedWhileItWasRecorded() {
    UpgradeProductPlugin plugin = plugin("recorded", false);
    doAnswer(invocation -> {
      service.stop();
      return null;
    }).when(settings).set(any(), any(), anyString(), any());
    service.addUpgradePlugin(plugin);

    service.start();

    verify(settings).set(any(), any(), anyString(), any());
    verify(plugin, never()).processUpgrade(any(), any());
  }

  /**
   * During the startup of the portal, the asynchronous upgrades wait for its
   * end. One that waits when the service is stopped isn't submitted.
   */
  @Test
  public void submitsNoWaitingUpgradeOnceStopped() throws Exception {
    UpgradeProductPlugin plugin = plugin("waiting", true);
    service.addUpgradePlugin(plugin);
    ExecutorService executor = spy(Executors.newCachedThreadPool());
    executorField().set(service, executor);
    PortalContainerPostInitTask task = startDuringThePortalStartup();

    service.stop();
    task.execute(null, portalContainer);

    verify(executor, never()).execute(any());
    verify(plugin, never()).processUpgrade(any(), any());
  }

  /**
   * A stop that comes while an upgrade is submitted raises nothing, as a failure
   * there would end the startup of the portal.
   */
  @Test
  public void raisesNothingWhenTheExecutorRefusesAnUpgrade() throws Exception {
    UpgradeProductPlugin plugin = plugin("refused", true);
    service.addUpgradePlugin(plugin);
    PortalContainerPostInitTask task = startDuringThePortalStartup();
    ((ExecutorService) executorField().get(service)).shutdown();

    task.execute(null, portalContainer);

    verify(plugin, never()).processUpgrade(any(), any());
  }

  /**
   * A server that stops while its upgrades wait for the end of the startup has
   * recorded nothing at an unchanged product version: the server that takes its
   * place runs them.
   */
  @Test
  public void leavesAWaitingUpgradeToTheNextServer() {
    productHasTheSameVersion();
    UpgradeProductPlugin waiting = ruledPlugin("waiting", true);
    service.addUpgradePlugin(waiting);
    PortalContainerPostInitTask task = startDuringThePortalStartup();
    service.stop();

    UpgradeProductPlugin taken = ruledPlugin("waiting", false);
    UpgradeProductService next = newService();
    next.addUpgradePlugin(taken);
    next.start();
    task.execute(null, portalContainer);

    verify(taken).processUpgrade(any(), any());
    verify(waiting, never()).processUpgrade(any(), any());
  }

  private UpgradeProductService newService() {
    return new UpgradeProductService(portalContainer, productInformations, settings, new InitParams());
  }

  private void productHasTheSameVersion() {
    try {
      when(productInformations.getPreviousVersion(anyString())).thenReturn("1");
    } catch (MissingProductInformationException e) {
      throw new IllegalStateException(e);
    }
  }

  private String pluginName(InvocationOnMock invocation) {
    return invocation.<Scope> getArgument(1).getId();
  }

  private SettingValue<String> record(InvocationOnMock invocation) {
    String record = records.get(pluginName(invocation));
    return record == null ? null : SettingValue.create(record);
  }

  /** A plugin that decides whether to run as the upgrade plugins do by default */
  private UpgradeProductPlugin ruledPlugin(String name, boolean async) {
    UpgradeProductPlugin plugin = plugin(name, async);
    doCallRealMethod().when(plugin).shouldProceedToUpgrade(any(), any(), any());
    doReturn(true).when(plugin).shouldProceedToUpgrade(any(), any());
    return plugin;
  }

  private PortalContainerPostInitTask startDuringThePortalStartup() {
    try (MockedStatic<PortalContainer> statics = mockStatic(PortalContainer.class)) {
      service.start();
      ArgumentCaptor<PortalContainerPostInitTask> task = ArgumentCaptor.forClass(PortalContainerPostInitTask.class);
      statics.verify(() -> PortalContainer.addInitTask(any(), task.capture()));
      return task.getValue();
    }
  }

  private UpgradeProductPlugin plugin(String name, boolean async) {
    UpgradeProductPlugin plugin = mock(UpgradeProductPlugin.class);
    when(plugin.getName()).thenReturn(name);
    when(plugin.isEnabled()).thenReturn(true);
    when(plugin.isAsyncUpgradeExecution()).thenReturn(async);
    when(plugin.shouldProceedToUpgrade(any(), any(), any())).thenReturn(true);
    return plugin;
  }

  private Field executorField() throws NoSuchFieldException {
    Field field = UpgradeProductService.class.getDeclaredField("executorService");
    field.setAccessible(true);
    return field;
  }
}
