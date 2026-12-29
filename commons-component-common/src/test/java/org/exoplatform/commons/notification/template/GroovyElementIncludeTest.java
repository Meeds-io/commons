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
package org.exoplatform.commons.notification.template;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import org.exoplatform.commons.api.notification.model.PluginKey;
import org.exoplatform.commons.api.notification.plugin.AbstractNotificationChildPlugin;
import org.exoplatform.commons.api.notification.plugin.config.PluginConfig;
import org.exoplatform.commons.api.notification.service.setting.PluginContainer;
import org.exoplatform.commons.api.notification.service.template.TemplateContext;
import org.exoplatform.container.ExoContainer;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.configuration.ConfigurationManager;
import org.exoplatform.services.cache.CacheService;

import groovy.text.GStringTemplateEngine;
import groovy.text.Template;

/**
 * The templates that a notification template includes (a mail's header and
 * footer): compiled once per path by the service instance that renders them,
 * when rendered through the service. The files come through the
 * {@link ConfigurationManager} of the current container, as in production, so
 * the number of loads is read on it.
 */
class GroovyElementIncludeTest {

  private static final String HEADER = "war:/notification/templates/mail/NotificationHeader.gtmpl";

  private static final String FOOTER = "war:/notification/templates/mail/NotificationFooter.gtmpl";

  /**
   * Used by the two-services test only: a template found under it was kept by
   * one of that test's services.
   */
  private static final String TWO_SERVICES_PATH = "war:/notification/templates/mail/TwoServicesHeader.gtmpl";

  /**
   * The current container is held by a weak reference: the test keeps it.
   */
  private ExoContainer container;

  private ConfigurationManager configurationManager;

  private TemplateContentTransformerService service;

  @BeforeEach
  void setUp() {
    configurationManager = mock(ConfigurationManager.class);
    container = containerOf(configurationManager);
    ExoContainerContext.setCurrentContainer(container);
    service = new TemplateContentTransformerService(mock(CacheService.class));
  }

  @AfterEach
  void tearDown() {
    ExoContainerContext.setCurrentContainer(null);
  }

  @Test
  void testTheSamePathIsLoadedAndCompiledOnceForTwoRenderings() throws Exception {
    stubFile(configurationManager, HEADER, "Hello $NAME,");
    stubFile(configurationManager, FOOTER, "Bye $NAME.");
    GroovyElement element = elementOf(service);

    assertEquals("Hello Ayoub,", render(element, HEADER, "Ayoub"));
    Template header = service.getIncludedTemplate(HEADER);
    assertEquals("Bye Ayoub.", render(element, FOOTER, "Ayoub"));
    Template footer = service.getIncludedTemplate(FOOTER);
    assertEquals("Hello Maya,", render(element, HEADER, "Maya"));
    assertEquals("Bye Maya.", render(element, FOOTER, "Maya"));

    assertSame(header, service.getIncludedTemplate(HEADER));
    assertSame(footer, service.getIncludedTemplate(FOOTER));
    assertNotSame(header, footer);
    verify(configurationManager, times(1)).getInputStream(HEADER);
    verify(configurationManager, times(1)).getInputStream(FOOTER);
  }

  @Test
  void testRenderingsOfOneIncludedTemplateDoNotShareTheirValues() throws Exception {
    // The template reads `prev` before it writes it: a rendering that saw the
    // variable of the previous one would print it instead of the dash
    stubFile(configurationManager,
             HEADER,
             "$NAME<% try { out << prev } catch (MissingPropertyException e) { out << '-' }; prev = NAME %>");
    GroovyElement element = elementOf(service);

    String first = render(element, HEADER, "Ayoub");
    String second = render(element, HEADER, "Maya");

    assertEquals("Ayoub-", first);
    assertEquals("Maya-", second);
    assertFalse(second.contains("Ayoub"));
  }

  @Test
  void testConcurrentRenderingsOfOneIncludedTemplateKeepTheirOwnValues() throws Exception {
    int threads = 16;
    int rounds = 25;
    // The load takes long enough for every thread to be inside it at the
    // first inclusion
    when(configurationManager.getInputStream(HEADER)).thenAnswer(invocation -> {
      Thread.sleep(100);
      return stream("Hello $NAME from the header");
    });
    Set<Template> templates = ConcurrentHashMap.newKeySet();
    List<String> errors = new CopyOnWriteArrayList<>();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    for (int thread = 0; thread < threads; thread++) {
      int id = thread;
      pool.submit(() -> {
        ExoContainerContext.setCurrentContainer(container);
        try {
          GroovyElement element = elementOf(service);
          start.await();
          for (int round = 0; round < rounds; round++) {
            String name = "user-" + id + "-" + round;
            String rendered = render(element, HEADER, name);
            if (!("Hello " + name + " from the header").equals(rendered)) {
              errors.add(name + " rendered " + rendered);
            }
            templates.add(service.getIncludedTemplate(HEADER));
          }
        } catch (Exception e) {
          errors.add(id + " failed with " + e);
        } finally {
          ExoContainerContext.setCurrentContainer(null);
        }
      });
    }
    start.countDown();
    pool.shutdown();
    assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));

    assertEquals(List.of(), errors);
    assertEquals(1, templates.size(), "The first calls of the threads must keep one template");
    verify(configurationManager, atMost(threads)).getInputStream(HEADER);
  }

  @Test
  void testAnIncludedTemplateCanIncludeAnotherOne() throws Exception {
    stubFile(configurationManager, HEADER, "<% _ctx.include(\"" + FOOTER + "\", _templateContext) %>outer-$NAME");
    stubFile(configurationManager, FOOTER, "inner-$NAME,");
    GroovyElement element = elementOf(service);

    assertEquals("inner-Ayoub,outer-Ayoub", renderNested(element, HEADER, "Ayoub"));
    assertEquals("inner-Maya,outer-Maya", renderNested(element, HEADER, "Maya"));

    verify(configurationManager, times(1)).getInputStream(HEADER);
    verify(configurationManager, times(1)).getInputStream(FOOTER);
  }

  @Test
  void testATemplateThatCouldNotBeLoadedIsLoadedAgainAtTheNextInclusion() throws Exception {
    when(configurationManager.getInputStream(HEADER)).thenThrow(new FileNotFoundException(HEADER))
                                                      .thenAnswer(invocation -> stream("Hello $NAME,"));
    GroovyElement element = elementOf(service);

    assertEquals("", render(element, HEADER, "Ayoub"));
    assertEquals("Hello Maya,", render(element, HEADER, "Maya"));
    Template kept = service.getIncludedTemplate(HEADER);
    assertEquals("Hello Ayoub,", render(element, HEADER, "Ayoub"));

    assertSame(kept, service.getIncludedTemplate(HEADER));
    verify(configurationManager, times(2)).getInputStream(HEADER);
  }

  @Test
  void testAnEmptyTemplateIsLoadedAgainAtTheNextInclusion() throws Exception {
    when(configurationManager.getInputStream(HEADER)).thenAnswer(invocation -> stream(""))
                                                      .thenAnswer(invocation -> stream("Hello $NAME,"));
    GroovyElement element = elementOf(service);

    assertEquals("", render(element, HEADER, "Ayoub"));
    assertEquals("Hello Maya,", render(element, HEADER, "Maya"));

    verify(configurationManager, times(2)).getInputStream(HEADER);
  }

  @Test
  void testWithoutConfigurationManagerTheInclusionRendersNothing() throws Exception {
    ExoContainer containerWithoutManager = containerOf(null);
    ExoContainerContext.setCurrentContainer(containerWithoutManager);
    stubFile(configurationManager, HEADER, "Hello $NAME,");

    assertEquals("", render(elementOf(service), HEADER, "Ayoub"));
    assertEquals("", render(new GroovyElement(), HEADER, "Ayoub"));

    ExoContainerContext.setCurrentContainer(container);
    assertEquals("Hello Ayoub,", render(elementOf(service), HEADER, "Ayoub"));
  }

  @Test
  void testTwoServicesKeepTheirOwnTemplatesForTheSamePath() throws Exception {
    ConfigurationManager managerOfSecond = mock(ConfigurationManager.class);
    ExoContainer secondContainer = containerOf(managerOfSecond);
    TemplateContentTransformerService secondService = new TemplateContentTransformerService(mock(CacheService.class));
    stubFile(configurationManager, TWO_SERVICES_PATH, "First $NAME");
    stubFile(managerOfSecond, TWO_SERVICES_PATH, "Second $NAME");

    assertEquals("First Ayoub", render(elementOf(service), TWO_SERVICES_PATH, "Ayoub"));
    ExoContainerContext.setCurrentContainer(secondContainer);
    assertEquals("Second Ayoub", render(elementOf(secondService), TWO_SERVICES_PATH, "Ayoub"));
    assertEquals("Second Maya", render(elementOf(secondService), TWO_SERVICES_PATH, "Maya"));
    ExoContainerContext.setCurrentContainer(container);
    assertEquals("First Maya", render(elementOf(service), TWO_SERVICES_PATH, "Maya"));

    assertNotSame(service.getIncludedTemplate(TWO_SERVICES_PATH), secondService.getIncludedTemplate(TWO_SERVICES_PATH));
    verify(configurationManager, times(1)).getInputStream(TWO_SERVICES_PATH);
    verify(managerOfSecond, times(1)).getInputStream(TWO_SERVICES_PATH);
  }

  @Test
  void testAnElementOutsideTheServiceLoadsAndCompilesAtEachInclusion() throws Exception {
    stubFile(configurationManager, HEADER, "Hello $NAME,");
    GroovyElement element = new GroovyElement();

    assertEquals("Hello Ayoub,", render(element, HEADER, "Ayoub"));
    assertEquals("Hello Maya,", render(element, HEADER, "Maya"));

    verify(configurationManager, times(2)).getInputStream(HEADER);
  }

  @Test
  void testProcessGroovyGetsTheIncludedTemplatesOfItsService() throws Exception {
    stubFile(configurationManager, HEADER, "<header>$NAME</header>");
    Template main = new GStringTemplateEngine().createTemplate("<% _ctx.include(\"" + HEADER + "\", _templateContext) %><p>$NAME</p>");
    AbstractNotificationChildPlugin plugin = mock(AbstractNotificationChildPlugin.class);
    when(plugin.getTemplateEngine()).thenReturn(main);
    PluginContainer pluginContainer = mock(PluginContainer.class);
    when(pluginContainer.getPlugin(any(PluginKey.class))).thenReturn(plugin);
    when(container.getComponentInstanceOfType(PluginContainer.class)).thenReturn(pluginContainer);
    PluginConfig pluginConfig = new PluginConfig();

    Answer<Object> realButForThePluginConfig = invocation -> {
      if ("getPluginConfig".equals(invocation.getMethod().getName())) {
        return pluginConfig;
      }
      return invocation.callRealMethod();
    };

    try (MockedStatic<TemplateUtils> templateUtils = mockStatic(TemplateUtils.class, realButForThePluginConfig)) {
      assertEquals("<header>Ayoub</header><p>Ayoub</p>", service.processGroovy(contextOf("Ayoub")));
      assertEquals("<header>Maya</header><p>Maya</p>", service.processGroovy(contextOf("Maya")));
    }

    verify(configurationManager, times(1)).getInputStream(HEADER);
  }

  private static ExoContainer containerOf(ConfigurationManager manager) {
    ExoContainer exoContainer = mock(ExoContainer.class);
    when(exoContainer.getComponentInstanceOfType(ConfigurationManager.class)).thenReturn(manager);
    return exoContainer;
  }

  private static void stubFile(ConfigurationManager manager, String path, String content) throws Exception {
    when(manager.getInputStream(path)).thenAnswer(invocation -> stream(content));
  }

  private static ByteArrayInputStream stream(String content) {
    return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
  }

  private static GroovyElement elementOf(TemplateContentTransformerService transformer) {
    return new GroovyElement().includedTemplates(transformer::getIncludedTemplate);
  }

  private static String render(GroovyElement element, String path, String name) throws Exception {
    TemplateContext ctx = new TemplateContext();
    StringWriter writer = new StringWriter();
    ctx.put("_writer", writer);
    ctx.put("NAME", name);
    element.include(path, ctx);
    return writer.toString();
  }

  private static String renderNested(GroovyElement element, String path, String name) throws Exception {
    TemplateContext ctx = new TemplateContext();
    StringWriter writer = new StringWriter();
    ctx.put("_writer", writer);
    ctx.put("_ctx", element);
    ctx.put("_templateContext", ctx);
    ctx.put("NAME", name);
    element.include(path, ctx);
    return writer.toString();
  }

  private static TemplateContext contextOf(String name) {
    TemplateContext ctx = new TemplateContext("TestMainPlugin", "en");
    ctx.put("NAME", name);
    return ctx;
  }

}
