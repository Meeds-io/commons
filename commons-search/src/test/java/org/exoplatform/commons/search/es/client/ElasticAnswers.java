/*
 * This file is part of the Meeds project (https://meeds.io/).
 *
 * Copyright (C) 2026 Meeds Association contact@meeds.io
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301, USA.
 */
package org.exoplatform.commons.search.es.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Answers given by a real search engine, kept with the test resources. In
 * <code>tasks-running.json</code>, the attributes of the node are emptied.
 */
public final class ElasticAnswers {

  private static final String VERSION = "elasticsearch-9.4.5";

  private ElasticAnswers() {
  }

  /**
   * @param name the file of the answer, without its extension
   * @return the body of the answer
   */
  public static String answer(String name) {
    String path = "/" + VERSION + "/" + name + ".json";
    try (InputStream answer = ElasticAnswers.class.getResourceAsStream(path)) {
      if (answer == null) {
        throw new IllegalStateException("No answer " + path);
      }
      return new String(answer.readAllBytes(), StandardCharsets.UTF_8).trim();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

}
