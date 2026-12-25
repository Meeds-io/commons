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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.mockito.AdditionalAnswers;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.testing.BaseExoTestCase;
import org.exoplatform.component.test.ConfigurationUnit;
import org.exoplatform.component.test.ConfiguredBy;
import org.exoplatform.component.test.ContainerScope;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.settings.jpa.JPASettingServiceImpl;
import org.exoplatform.settings.jpa.SettingsDAO;
import org.exoplatform.web.security.codec.AbstractCodec;

/**
 * The secret shared by the nodes of a cluster in the settings store of a
 * running kernel: the platform's JPA settings service on its JPA DAOs and on
 * HSQLDB, with the unique key on a setting. A node is a resolver: two of them
 * share one store. The codec is a stand-in that tells two keys apart.
 */
@ConfiguredBy({
  @ConfigurationUnit(scope = ContainerScope.ROOT, path = "conf/configuration.xml"),
  @ConfigurationUnit(scope = ContainerScope.PORTAL, path = "conf/portal/configuration.xml"),
  @ConfigurationUnit(scope = ContainerScope.PORTAL, path = "conf/exo.portal.component.settings-configuration-local.xml")
})
public class OortSecretResolverStoreTest extends BaseExoTestCase {

  private static final String   KEY_A = "a:";

  private static final String   KEY_B = "b:";

  private JPASettingServiceImpl settingStore;

  @Override
  protected void setUp() throws Exception {
    begin();
    settingStore = getContainer().getComponentInstanceOfType(JPASettingServiceImpl.class);
    assertTrue("the settings are not stored in the database",
               getContainer().getComponentInstanceOfType(SettingsDAO.class) instanceof org.exoplatform.settings.jpa.dao.SettingsDAO);
    removeStored();
  }

  @Override
  protected void tearDown() throws Exception {
    removeStored();
    end();
  }

  public void testTwoNodesStartingTogetherKeepOneSecret() throws Exception {
    CountDownLatch bothFoundNone = new CountDownLatch(2);
    ExecutorService nodes = Executors.newFixedThreadPool(2);
    try {
      Future<String> first = nodes.submit(start(storeWaitingForBothToFindNone(bothFoundNone)));
      Future<String> second = nodes.submit(start(storeWaitingForBothToFindNone(bothFoundNone)));

      String secret = first.get(60, TimeUnit.SECONDS);

      assertNotNull(secret);
      assertEquals(secret, second.get(60, TimeUnit.SECONDS));
      assertEquals(secret, decodedStoredValue());
      assertEquals(1, storedRows());
    } finally {
      nodes.shutdownNow();
    }
  }

  public void testAValueStoredLateIsKept() throws Exception {
    String secret = node(settingStore, KEY_A).resolve(null);
    String stored = storedValue();
    // the late node read the store before the first one stored
    SettingService lateStore = mock(SettingService.class, AdditionalAnswers.delegatesTo(settingStore));
    doReturn(null).doAnswer(AdditionalAnswers.delegatesTo(settingStore)).when(lateStore).getFromStore(any(), any(), any());

    assertEquals(secret, node(lateStore, KEY_A).resolve(null));

    assertEquals(stored, storedValue());
    assertEquals(1, storedRows());
  }

  public void testAFailedReadStoresNothing() throws Exception {
    SettingService failingStore = mock(SettingService.class, AdditionalAnswers.delegatesTo(settingStore));
    doThrow(new IllegalStateException("database down")).doAnswer(AdditionalAnswers.delegatesTo(settingStore))
                                                       .when(failingStore)
                                                       .getFromStore(any(), any(), any());

    assertNull(node(failingStore, KEY_A).resolve(null));

    assertNull(storedValue());
  }

  public void testAStoreOfAnotherKeyKeepsTheStoredValue() throws Exception {
    node(settingStore, KEY_A).resolve(null);
    String stored = storedValue();
    SettingService lateStore = mock(SettingService.class, AdditionalAnswers.delegatesTo(settingStore));
    doReturn(null).doAnswer(AdditionalAnswers.delegatesTo(settingStore)).when(lateStore).getFromStore(any(), any(), any());

    assertNull(node(lateStore, KEY_B).resolve(null));
    assertNull(node(settingStore, KEY_B).resolve(null));

    assertEquals(stored, storedValue());
  }

  public void testABlankStoredValueIsReplaced() throws Exception {
    settingStore.set(Context.GLOBAL,
                     OortSecretResolver.SETTING_SCOPE,
                     OortSecretResolver.SETTING_KEY,
                     SettingValue.create(" "));

    String secret = node(settingStore, KEY_A).resolve(null);

    assertNotNull(secret);
    assertEquals(secret, decodedStoredValue());
    assertEquals(1, storedRows());
  }

  private Callable<String> start(SettingService store) {
    return () -> {
      ExoContainerContext.setCurrentContainer(getContainer());
      return node(store, KEY_A).resolve(null);
    };
  }

  /**
   * A node's store whose first read returns only once both nodes have read:
   * both find no value before either stores one.
   */
  private SettingService storeWaitingForBothToFindNone(CountDownLatch bothFoundNone) {
    SettingService store = mock(SettingService.class, AdditionalAnswers.delegatesTo(settingStore));
    AtomicBoolean firstRead = new AtomicBoolean(true);
    doAnswer(invocation -> {
      SettingValue<?> value = settingStore.getFromStore(Context.GLOBAL,
                                                        OortSecretResolver.SETTING_SCOPE,
                                                        OortSecretResolver.SETTING_KEY);
      if (firstRead.getAndSet(false)) {
        assertNull(value);
        bothFoundNone.countDown();
        assertTrue(bothFoundNone.await(30, TimeUnit.SECONDS));
      }
      return value;
    }).when(store).getFromStore(any(), any(), any());
    return store;
  }

  private OortSecretResolver node(SettingService store, String key) {
    AbstractCodec codec = mock(AbstractCodec.class);
    when(codec.encode(anyString())).thenAnswer(invocation -> key + invocation.getArgument(0));
    when(codec.decode(anyString())).thenAnswer(invocation -> {
      String value = invocation.getArgument(0);
      if (!value.startsWith(key)) {
        throw new IllegalStateException("encoded with another key");
      }
      return value.substring(key.length());
    });
    return new OortSecretResolver(getContainer(), store, codec, 0, System::currentTimeMillis);
  }

  private String storedValue() {
    SettingValue<?> value = settingStore.getFromStore(Context.GLOBAL,
                                                      OortSecretResolver.SETTING_SCOPE,
                                                      OortSecretResolver.SETTING_KEY);
    return value == null ? null : value.getValue().toString();
  }

  private String decodedStoredValue() {
    String stored = storedValue();
    return stored.substring(stored.indexOf(OortSecretResolver.STORED_AT_SEPARATOR) + 1 + KEY_A.length());
  }

  private long storedRows() {
    return getContainer().getComponentInstanceOfType(SettingsDAO.class)
                         .findAll()
                         .stream()
                         .filter(setting -> OortSecretResolver.SETTING_KEY.equals(setting.getName()))
                         .count();
  }

  private void removeStored() {
    settingStore.remove(Context.GLOBAL, OortSecretResolver.SETTING_SCOPE, OortSecretResolver.SETTING_KEY);
  }

}
