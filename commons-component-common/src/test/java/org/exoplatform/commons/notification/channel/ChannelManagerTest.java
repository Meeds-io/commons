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
package org.exoplatform.commons.notification.channel;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;

import org.exoplatform.commons.api.notification.channel.AbstractChannel;
import org.exoplatform.commons.api.notification.channel.ChannelManager;
import org.exoplatform.commons.api.notification.model.ChannelKey;
import org.exoplatform.commons.api.notification.model.PluginKey;
import org.exoplatform.commons.notification.BaseNotificationTestCase;
import org.exoplatform.commons.notification.plugin.PluginTest;

import groovy.text.GStringTemplateEngine;
import groovy.text.Template;

public class ChannelManagerTest extends BaseNotificationTestCase {
  private ChannelManager manager;
  
  @Override
  public void setUp() throws Exception {
    super.setUp();
    manager = getService(ChannelManager.class);
  }

  @Override
  public void tearDown() throws Exception {
    super.tearDown();
  }
  
  public void testChannelSize() throws Exception {
    assertTrue(manager.sizeChannels() > 0);
  }
  
  public void testGetChannel() throws Exception {
    AbstractChannel channel = manager.getChannel(ChannelKey.key(MailChannel.ID));
    assertTrue(channel != null);
    String actual = channel.getTemplateFilePath(PluginKey.key(PluginTest.ID));
    String expected = "classpath:/groovy/notification/template/TestPlugin.gtmpl";
    assertEquals(expected, actual);
  }

  public void testTheTemplatesAreNotCompiledAtTheStart() throws Exception {
    GStringTemplateEngine engine = spy(new GStringTemplateEngine());
    GStringTemplateEngine previousEngine = replaceEngine(engine);
    try {
      ((ChannelManagerImpl) manager).start();
      verify(engine, never()).createTemplate(anyString());

      Template template = manager.getChannel(ChannelKey.key(MailChannel.ID))
                                 .getTemplateBuilder(PluginKey.key(PluginTest.ID))
                                 .getTemplateEngine();
      assertNotNull(template.make());
      verify(engine, times(1)).createTemplate(contains("the test plugin: $VALUE"));
    } finally {
      replaceEngine(previousEngine);
      ((ChannelManagerImpl) manager).start();
    }
  }

  private GStringTemplateEngine replaceEngine(GStringTemplateEngine engine) throws ReflectiveOperationException {
    Field field = ChannelManagerImpl.class.getDeclaredField("gTemplateEngine");
    field.setAccessible(true); // NOSONAR
    GStringTemplateEngine previousEngine = (GStringTemplateEngine) field.get(manager);
    field.set(manager, engine);
    return previousEngine;
  }
}
