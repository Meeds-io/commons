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

import java.util.Map;

import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

import groovy.lang.GString;
import groovy.lang.Writable;
import groovy.text.Template;
import groovy.text.TemplateEngine;

/**
 * A notification template compiled when the first message needs it. The add-ons
 * bring more than a hundred templates, a server uses some of them only, and
 * compiling them all delays its start.
 */
public class LazyGroovyTemplate implements Template {

  private static final Log     LOG = ExoLogger.getLogger(LazyGroovyTemplate.class);

  private final TemplateEngine engine;

  private final String         name;

  /** Released once compiled */
  private String               source;

  /** Null when it doesn't compile */
  private Template             template;

  /** Set once {@link #template} is */
  private volatile boolean     compiled;

  /**
   * @param engine compiles the template
   * @param source text of the template
   * @param name   what the log names when the template doesn't compile
   */
  public LazyGroovyTemplate(TemplateEngine engine, String source, String name) {
    this.engine = engine;
    this.source = source;
    this.name = name;
  }

  @Override
  public Writable make() {
    return make(null);
  }

  @Override
  @SuppressWarnings("rawtypes")
  public Writable make(Map binding) {
    Template compiledTemplate = getTemplate();
    return compiledTemplate == null ? GString.EMPTY : compiledTemplate.make(binding);
  }

  private Template getTemplate() {
    if (!compiled) {
      synchronized (this) {
        if (!compiled) {
          template = compile();
          source = null;
          compiled = true;
        }
      }
    }
    return template;
  }

  private Template compile() {
    try {
      return engine.createTemplate(source);
    } catch (Exception e) {
      LOG.warn("Failed to build groovy template engine for: {}. An empty message will be used", name, e);
      return null;
    }
  }

}
