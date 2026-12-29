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
package org.mortbay.cometd.continuation;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.LongSupplier;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.container.ExoContainer;
import org.exoplatform.container.component.RequestLifeCycle;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.exoplatform.web.security.codec.AbstractCodec;

/**
 * Resolves the secret the nodes of a cluster share to trust each other's
 * cometd connections: the configured one when it is the deployment's own,
 * otherwise a random one that the first node to start stores in the global
 * settings, encrypted with the platform codec, and every node reads. The nodes
 * of a cluster share the codec key: the codec refuses to start a node whose key
 * differs from the one the database knows. The settings are read and written
 * through the settings store itself, never through its cache: a read that
 * fails is told apart from a value that is not stored.
 */
class OortSecretResolver {

  static final String       DEFAULT_SECRET = "exo";

  static final String       SETTING_KEY    = "oortSecret";

  static final Scope        SETTING_SCOPE  = Scope.APPLICATION.id("cometd");

  /**
   * How long after it was stored a value may still be replaced by the store of
   * a node that started at the same time, one of an earlier version or one that
   * found a blank value: a node that finds a value as young reads it again once
   * the stores landed. Far above the clock skew a cluster tolerates.
   */
  static final long         STORE_WINDOW_MILLIS = 60_000;

  /**
   * Separates the instant a value was stored from the encoded secret.
   */
  static final char         STORED_AT_SEPARATOR = ':';

  private static final SecureRandom RANDOM = new SecureRandom();

  private static final Log  LOG            = ExoLogger.getLogger(OortSecretResolver.class);

  private final ExoContainer   container;

  private final SettingService settingStore;

  private final AbstractCodec  codec;

  private final long           settleMillis;

  private final LongSupplier   clock;

  OortSecretResolver(ExoContainer container,
                     SettingService settingStore,
                     AbstractCodec codec,
                     long settleMillis,
                     LongSupplier clock) {
    this.container = container;
    this.settingStore = settingStore;
    this.codec = codec;
    this.settleMillis = settleMillis;
    this.clock = clock;
  }

  /**
   * @param secret a configured secret
   * @return true when the secret is set and is not the public default one
   */
  static boolean isOwnSecret(String secret) {
    return secret != null && !secret.isBlank() && !DEFAULT_SECRET.equals(secret.trim());
  }

  /**
   * @param configuredSecret the secret the deployment configured, if any
   * @return the configured secret when it is the deployment's own, else the
   *         stored shared secret, stored first when no node did. A secret is
   *         stored only where no value is stored: the database keeps the first
   *         one, however late another node writes, and the value returned is the
   *         one read back from the database. A blank value holds no secret: each
   *         node that finds it replaces it. A node that stored, or tried to, or
   *         that found a value stored less than {@link #STORE_WINDOW_MILLIS} ago,
   *         waits and reads the database again. A node that finds an older value
   *         keeps it at once, with no wait. A value the store cannot read, that
   *         the codec refuses, or that decodes to no own secret is never
   *         replaced: the node resolves no secret instead. The codec does not
   *         refuse every value encoded under another key, but the nodes of a
   *         cluster share one key.
   *         <p>
   *         The wait is for the stores that replace a value: the one of a node of
   *         an earlier version, and the one of a node that found a blank value.
   *         <p>
   *         The wait is a blocking {@link Thread#sleep(long)} of the calling
   *         thread: called from the Oort configuration of the CometD servlet,
   *         that is the thread of the portal container's post-init task that
   *         initializes the servlet. For up to the settle time, it delays the
   *         rest of the servlet's initialization, the start of the Oort and its
   *         connections to the other nodes among it, and the tasks that follow
   *         on that thread. It is spent only by a node that stored a value, or
   *         found one stored less than {@link #STORE_WINDOW_MILLIS} ago.
   * @throws InterruptedException when interrupted while waiting for the stores
   */
  String resolve(String configuredSecret) throws InterruptedException {
    if (isOwnSecret(configuredSecret)) {
      return configuredSecret;
    }
    String storedValue;
    try {
      storedValue = readStoredValue();
      if (storedValue == null || storedValue.isBlank()) {
        storeNewSecret(storedValue != null);
      } else if (!isYoung(storedValue)) {
        return decode(storedValue);
      }
      Thread.sleep(settleMillis);
      storedValue = readStoredValue();
    } catch (RuntimeException e) {
      LOG.error("The secret shared by the nodes of the cluster cannot be read from the global settings: this node refuses the other nodes",
                e);
      return null;
    }
    return storedValue == null || storedValue.isBlank() ? null : decode(storedValue);
  }

  private void storeNewSecret(boolean overBlankValue) {
    try {
      if (storeSecret(generateSecret(), overBlankValue)) {
        LOG.info("Stored a new secret shared by the nodes of the cluster");
      } else {
        LOG.info("A secret shared by the nodes of the cluster is already stored: reading it");
      }
    } catch (RuntimeException e) {
      LOG.info("Could not store a new secret shared by the nodes of the cluster: reading the stored one back");
      LOG.debug("Store of the secret shared by the nodes of the cluster failed", e);
    }
  }

  /**
   * @param storedValue a stored value
   * @return true when it was stored less than {@link #STORE_WINDOW_MILLIS}
   *         ago; a value stored with no instant is not
   */
  private boolean isYoung(String storedValue) {
    long storedAt = storedAt(storedValue);
    return storedAt > 0 && clock.getAsLong() - storedAt < STORE_WINDOW_MILLIS;
  }

  private static long storedAt(String storedValue) {
    int separator = storedValue.indexOf(STORED_AT_SEPARATOR);
    if (separator <= 0) {
      return 0;
    }
    try {
      return Long.parseLong(storedValue.substring(0, separator));
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private String decode(String storedValue) {
    String encodedSecret = storedAt(storedValue) > 0 ? storedValue.substring(storedValue.indexOf(STORED_AT_SEPARATOR) + 1)
                                                     : storedValue;
    try {
      String secret = codec.decode(encodedSecret);
      if (isOwnSecret(secret)) {
        return secret;
      }
    } catch (RuntimeException e) {
      LOG.debug("Decoding the secret shared by the nodes of the cluster failed", e);
    }
    LOG.error("The secret shared by the nodes of the cluster, stored in the global settings, is not a secret this node can use: it is left as is");
    return null;
  }

  private String readStoredValue() {
    RequestLifeCycle.begin(container);
    try {
      SettingValue<?> value = settingStore.getFromStore(Context.GLOBAL, SETTING_SCOPE, SETTING_KEY);
      return value == null || value.getValue() == null ? null : value.getValue().toString();
    } finally {
      RequestLifeCycle.end();
    }
  }

  /**
   * Stores a secret where no value is stored, so that the first one stored
   * stays. A blank value holds no secret: the secret replaces it.
   *
   * @return true when this call stored the secret
   */
  private boolean storeSecret(String secret, boolean overBlankValue) {
    RequestLifeCycle.begin(container);
    try {
      SettingValue<?> value = SettingValue.create(clock.getAsLong() + String.valueOf(STORED_AT_SEPARATOR) + codec.encode(secret));
      if (overBlankValue) {
        settingStore.set(Context.GLOBAL, SETTING_SCOPE, SETTING_KEY, value);
        return true;
      }
      return settingStore.setIfAbsent(Context.GLOBAL, SETTING_SCOPE, SETTING_KEY, value);
    } finally {
      RequestLifeCycle.end();
    }
  }

  private static String generateSecret() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
