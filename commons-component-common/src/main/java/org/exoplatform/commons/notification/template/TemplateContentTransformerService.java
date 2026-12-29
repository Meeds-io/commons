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
package org.exoplatform.commons.notification.template;

import static org.exoplatform.commons.notification.template.TemplateUtils.getExcerptSubject;
import static org.exoplatform.commons.notification.template.TemplateUtils.getPluginConfig;
import static org.exoplatform.commons.notification.template.TemplateUtils.loadGroovyElement;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.StringEscapeUtils;

import org.exoplatform.commons.api.notification.plugin.config.PluginConfig;
import org.exoplatform.commons.api.notification.service.template.TemplateContext;
import org.exoplatform.commons.api.notification.template.Element;
import org.exoplatform.commons.api.notification.template.ElementVisitor;
import org.exoplatform.commons.notification.NotificationUtils;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.ExoCache;

import groovy.text.GStringTemplateEngine;
import groovy.text.Template;
import lombok.SneakyThrows;

public class TemplateContentTransformerService {


  private static final String       SIMPLE_TEMPLATE_KEY = "Simple.%s.%s";

  private ExoCache<String, Element> cacheTemplate;

  private final Map<String, Template> includedTemplates = new ConcurrentHashMap<>();

  public TemplateContentTransformerService(CacheService cacheService) {
    this.cacheTemplate = cacheService.getCacheInstance("commons.subject");
  }

  /**
   * Transform a {@link TemplateContext} with groovy template to a Text (used in
   * Mail Notif by example)
   * 
   * @param ctx {@link TemplateContext}
   * @return String result after executing Groovy Template content
   */
  public String processGroovy(TemplateContext ctx) {
    Element groovyElement = loadGroovyElement(ctx.getPluginId(), ctx.getLanguage());
    if (groovyElement instanceof GroovyElement element) {
      element.includedTemplates(this::getIncludedTemplate);
    }
    ElementVisitor visitor = new GroovyElementVisitor();
    return visitor.with(ctx).visit(groovyElement).out();
  }

  /**
   * Transform a {@link TemplateContext} to a Subject Text (used in Mail by
   * example)
   * 
   * @param ctx {@link TemplateContext}
   * @return Subject
   */
  public String processSubject(TemplateContext ctx) {
    Element subjectElement = getSubjectElement(ctx);
    ctx.forEach((k, v) -> {
      if (v instanceof String s) {
        ctx.put(k, transform(s, ctx));
      }
    });
    String subject = getSubject(ctx);
    if (StringUtils.isNotBlank(subject)) {
      ctx.put("SUBJECT", getExcerptSubject(subject));
      return subjectElement.accept(SimpleElementVistior.instance().with(ctx)).out();
    } else {
      subject = subjectElement.accept(SimpleElementVistior.instance().with(ctx)).out();
      return getExcerptSubject(subject);
    }
  }

  /**
   * Gets the compiled template that a notification template includes by its
   * path. It is loaded and compiled at the first inclusion, then kept by this
   * service instance for as long as it runs, as the main template of a
   * notification is kept from its registration: the file is not read again.
   * Each rendering clones the compiled closure and binds it to its own
   * context: renderings share the compiled class and its script instance,
   * which keeps no rendering's values. Two threads that include a path for the
   * first time may both compile it; one result is kept and both get it. A
   * template whose file can't be read, or is empty, is not kept: it renders
   * nothing and the next inclusion reads the file again.
   *
   * @param  templatePath the path of the included template
   * @return              the compiled template, kept or not
   */
  @SneakyThrows
  Template getIncludedTemplate(String templatePath) {
    Template kept = includedTemplates.get(templatePath);
    if (kept != null) {
      return kept;
    }
    String text = TemplateUtils.loadGroovyTemplate(templatePath);
    Template template = new GStringTemplateEngine().createTemplate(text);
    if (StringUtils.isEmpty(text)) {
      return template;
    }
    Template concurrent = includedTemplates.putIfAbsent(templatePath, template);
    return concurrent == null ? template : concurrent;
  }

  protected String getSubject(TemplateContext ctx) {
    return transform((String) ctx.get("SUBJECT"), ctx);
  }

  protected String transform(String value, TemplateContext ctx) { // NOSONAR
    return value == null ? null : StringEscapeUtils.unescapeHtml4(value);
  }

  private Element getSubjectElement(TemplateContext ctx) {
    String key = getCacheKey(SIMPLE_TEMPLATE_KEY, ctx.getPluginId(), ctx.getLanguage());
    Element subjectElement = cacheTemplate.get(key);
    if (subjectElement == null) {
      PluginConfig templateConfig = getPluginConfig(ctx.getPluginId());
      subjectElement = NotificationUtils.getSubject(templateConfig, ctx.getPluginId(), ctx.getLanguage()).addNewLine(false);
      cacheTemplate.put(key, subjectElement);
    }
    return subjectElement;
  }

  protected String getCacheKey(String pattern, String pluginId, String language) {
    return String.format(pattern, pluginId, language);
  }

}
