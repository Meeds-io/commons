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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.slf4j.LoggerFactory;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.info.ProductInformations;
import org.exoplatform.commons.upgrade.UpgradeProductPlugin;
import org.exoplatform.commons.upgrade.UpgradeProductService;
import org.exoplatform.container.ExoContainer;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.spi.ComponentAdapter;
import org.exoplatform.container.xml.InitParams;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * The server that runs the upgrade service holds its place in the cluster until
 * the service has stopped.
 */
public class UpgradeProductServicePlaceTest {

  private static final String PLUGIN = "breaking";

  /**
   * An asynchronous upgrade that an error ends is logged and not recorded as
   * done, and doesn't keep the server from giving the place back.
   */
  @Test
  public void givesThePlaceBackAfterAnAsynchronousUpgradeThatFailed() throws Exception {
    PortalContainer portalContainer = mock(PortalContainer.class);
    when(portalContainer.isStarted()).thenReturn(true);
    ProductInformations productInformations = mock(ProductInformations.class);
    when(productInformations.getVersion(anyString())).thenReturn("1");
    AtomicReference<String> record = new AtomicReference<>();
    AtomicReference<String> place = new AtomicReference<>();
    SettingService settings = settings(record, place);
    UpgradeProductService service = new UpgradeProductService(portalContainer, productInformations, settings, new InitParams());
    UpgradeProductPlugin plugin = mock(UpgradeProductPlugin.class);
    when(plugin.getName()).thenReturn(PLUGIN);
    when(plugin.isEnabled()).thenReturn(true);
    when(plugin.isAsyncUpgradeExecution()).thenReturn(true);
    when(plugin.shouldProceedToUpgrade(any(), any(), any())).thenReturn(true);
    doThrow(new NoClassDefFoundError("A class is missing")).when(plugin).beforeUpgrade();
    service.addUpgradePlugin(plugin);
    StartableClusterService cluster = new StartableClusterService(container(service),
                                                                  settings,
                                                                  "node-a",
                                                                  true,
                                                                  System::nanoTime,
                                                                  Executors.newSingleThreadScheduledExecutor(),
                                                                  Executors.newSingleThreadScheduledExecutor());
    Logger logger = (Logger) LoggerFactory.getLogger(UpgradeProductService.class);
    List<String> errors = new CopyOnWriteArrayList<>();
    AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
      @Override
      protected void append(ILoggingEvent event) {
        if (event.getLevel() == Level.ERROR) {
          errors.add(event.getFormattedMessage());
        }
      }
    };
    appender.setContext(logger.getLoggerContext());
    appender.start();
    logger.addAppender(appender);
    try {
      cluster.start();
      assertFalse("The server holds the place", place.get().isEmpty());

      // Waits for the upgrade to end: its place is given back only once stopped
      service.stop();
      assertTrue(upgradesOf(service).awaitTermination(10, TimeUnit.SECONDS));
      cluster.stop();

      assertEquals("The place is given back", "", place.get());
      assertEquals("The upgrade isn't recorded as done", "0;0", record.get());
      assertTrue("The failure is logged", errors.stream().anyMatch(message -> message.contains(PLUGIN)));
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      ExoContainerContext.setCurrentContainer(null);
    }
  }

  /** The settings store, holding the record of the plugin and the place */
  private SettingService settings(AtomicReference<String> record, AtomicReference<String> place) {
    SettingService settings = mock(SettingService.class);
    doAnswer(invocation -> {
      record.set(invocation.<SettingValue<String>> getArgument(3).getValue());
      return null;
    }).when(settings).set(any(), any(), anyString(), any());
    when(settings.getFromStore(any(), any(), anyString())).thenAnswer(invocation -> place.get() == null ? null
                                                                                                       : SettingValue.create(place.get()));
    when(settings.setIfAbsent(any(), any(), anyString(), any())).thenAnswer(invocation -> {
      return place.compareAndSet(null, invocation.<SettingValue<String>> getArgument(3).getValue());
    });
    when(settings.replace(any(), any(), anyString(), any(), any())).thenAnswer(invocation -> {
      if (!invocation.<SettingValue<String>> getArgument(3).getValue().equals(place.get())) {
        return false;
      }
      place.set(invocation.<SettingValue<String>> getArgument(4).getValue());
      return true;
    });
    return settings;
  }

  @SuppressWarnings("unchecked")
  private ExoContainer container(UpgradeProductService service) {
    ExoContainer container = mock(ExoContainer.class);
    ComponentAdapter<StartableClusterAware> adapter = mock(ComponentAdapter.class);
    when(adapter.getComponentKey()).thenReturn(UpgradeProductService.class);
    doReturn(List.of(adapter)).when(container).getComponentAdaptersOfType(StartableClusterAware.class);
    doReturn(service).when(container).getComponentInstance(UpgradeProductService.class);
    return container;
  }

  private ExecutorService upgradesOf(UpgradeProductService service) throws ReflectiveOperationException {
    Field field = UpgradeProductService.class.getDeclaredField("executorService");
    field.setAccessible(true);
    return (ExecutorService) field.get(service);
  }
}
