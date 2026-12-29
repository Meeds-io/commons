/**
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2026 Meeds Association contact@meeds.io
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import groovy.lang.Writable;
import groovy.text.GStringTemplateEngine;
import groovy.text.Template;
import groovy.text.TemplateEngine;

public class LazyGroovyTemplateTest {

  private static final String SOURCE = "Hello $USER, <%= 1 + 1 %>";

  @Test
  public void testTheTemplateIsCompiledOnceWhenItIsUsed() throws Exception {
    TemplateEngine engine = spy(new GStringTemplateEngine());
    Template template = new LazyGroovyTemplate(engine, SOURCE, "Plugin");
    verify(engine, never()).createTemplate(anyString());

    assertEquals("Hello root, 2", write(template.make(binding("root"))));
    assertEquals("Hello mary, 2", write(template.make(binding("mary"))));
    verify(engine, times(1)).createTemplate(SOURCE);
  }

  @Test
  public void testTheTemplateIsCompiledOnceForThreadsThatNeedItTogether() throws Exception {
    int threads = 8;
    CountDownLatch waiting = new CountDownLatch(threads);
    TemplateEngine engine = mock(TemplateEngine.class);
    when(engine.createTemplate(anyString())).thenAnswer(invocation -> {
      waiting.await(1, TimeUnit.SECONDS); // The other threads have come meanwhile
      return new GStringTemplateEngine().createTemplate(invocation.<String>getArgument(0));
    });
    Template template = new LazyGroovyTemplate(engine, SOURCE, "Plugin");

    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<String>> messages = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        String user = "user" + i;
        messages.add(executor.submit(() -> {
          waiting.countDown();
          return write(template.make(binding(user)));
        }));
      }
      for (int i = 0; i < threads; i++) {
        assertEquals("Hello user" + i + ", 2", messages.get(i).get(30, TimeUnit.SECONDS));
      }
    } finally {
      executor.shutdownNow();
    }
    verify(engine, times(1)).createTemplate(anyString());
  }

  @Test
  public void testATemplateThatDoesNotCompileGivesAnEmptyMessage() throws Exception {
    TemplateEngine engine = spy(new GStringTemplateEngine());
    Template template = new LazyGroovyTemplate(engine, "Hello <% if ( %>", "Plugin");

    assertEquals("", write(template.make(binding("root"))));
    assertEquals("", write(template.make()));
    verify(engine, times(1)).createTemplate(anyString());
  }

  private static Map<String, Object> binding(String user) {
    Map<String, Object> binding = new HashMap<>();
    binding.put("USER", user);
    return binding;
  }

  private static String write(Writable writable) throws Exception {
    StringWriter writer = new StringWriter();
    writable.writeTo(writer);
    return writer.toString();
  }

}
