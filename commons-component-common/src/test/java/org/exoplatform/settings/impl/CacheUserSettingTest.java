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
package org.exoplatform.settings.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import org.exoplatform.commons.api.notification.model.UserSetting;
import org.exoplatform.services.cache.CacheService;
import org.exoplatform.services.cache.concurrent.ConcurrentFIFOExoCache;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.settings.jpa.CacheUserSettingServiceImpl;
import org.exoplatform.settings.jpa.JPAUserSettingServiceImpl;

import io.meeds.common.TransactionCallbacks;

public class CacheUserSettingTest {

  private static final String USER_ID = "demo";
  private CacheService cacheService;
  private JPAUserSettingServiceImpl userSettingServiceImpl;
  private CacheUserSettingServiceImpl cacheUserSettingServiceImpl;
  private ListenerService listenerService;
  private UserSetting userSetting = new UserSetting();

  @Before
  public void setUp() throws Exception {
    cacheService = mock(CacheService.class);
    userSettingServiceImpl = mock(JPAUserSettingServiceImpl.class);
    listenerService = mock(ListenerService.class);

    userSetting.setUserId(USER_ID);

    when(cacheService.getCacheInstance(CacheUserSettingServiceImpl.CACHE_NAME)).thenReturn(new ConcurrentFIFOExoCache<>());
    when(userSettingServiceImpl.get(USER_ID)).thenReturn(userSetting);

    cacheUserSettingServiceImpl = new CacheUserSettingServiceImpl(cacheService, listenerService, userSettingServiceImpl);
  }

  /**
   * A node records the first stamp of the defaults it reads without clearing
   * the cache, and clears it when the stamp changes afterwards.
   */
  @Test
  public void testTheFirstStampIsRecordedWithoutAClearAndAChangeClears() {
    ConcurrentFIFOExoCache<String, UserSetting> cache = spy(new ConcurrentFIFOExoCache<>());
    when(cacheService.getCacheInstance(CacheUserSettingServiceImpl.CACHE_NAME)).thenReturn((ConcurrentFIFOExoCache) cache);
    CacheUserSettingServiceImpl service = new CacheUserSettingServiceImpl(cacheService, listenerService, userSettingServiceImpl);
    when(userSettingServiceImpl.getDefaultSettingsStamp()).thenReturn("first");

    service.get(USER_ID);
    service.get(USER_ID);
    verify(cache, never()).clearCache();

    when(userSettingServiceImpl.getDefaultSettingsStamp()).thenReturn("second");
    service.get(USER_ID);
    verify(cache, times(1)).clearCache();
  }

  /**
   * A node that first reads no stamp, before the defaults ever changed, clears
   * the cache at the first change.
   */
  @Test
  public void testTheFirstChangeAfterNoStampClears() {
    ConcurrentFIFOExoCache<String, UserSetting> cache = spy(new ConcurrentFIFOExoCache<>());
    when(cacheService.getCacheInstance(CacheUserSettingServiceImpl.CACHE_NAME)).thenReturn((ConcurrentFIFOExoCache) cache);
    CacheUserSettingServiceImpl service = new CacheUserSettingServiceImpl(cacheService, listenerService, userSettingServiceImpl);
    when(userSettingServiceImpl.getDefaultSettingsStamp()).thenReturn(null);

    service.get(USER_ID);
    verify(cache, never()).clearCache();

    when(userSettingServiceImpl.getDefaultSettingsStamp()).thenReturn("first");
    service.get(USER_ID);
    verify(cache, times(1)).clearCache();
  }

  @Test
  public void testGetUserSetting() {
    cacheUserSettingServiceImpl.get(USER_ID);
    verify(userSettingServiceImpl, times(1)).get(USER_ID);

    cacheUserSettingServiceImpl.get(USER_ID);
    verify(userSettingServiceImpl, times(1)).get(USER_ID);
  }

  /**
   * The cache hands out a copy of the loaded settings: a disabled user must
   * stay disabled in it, on the loading call and on the cached ones, or every
   * notification lifecycle delivers to that user (EXO-90779).
   */
  @Test
  public void testGetKeepsTheEnabledStatus() {
    UserSetting disabledSetting = new UserSetting();
    disabledSetting.setUserId(USER_ID);
    disabledSetting.setEnabled(false);
    UserSetting enabledSetting = new UserSetting();
    enabledSetting.setUserId(USER_ID);
    when(userSettingServiceImpl.get(USER_ID)).thenReturn(disabledSetting, enabledSetting);

    assertFalse(cacheUserSettingServiceImpl.get(USER_ID).isEnabled());
    assertFalse(cacheUserSettingServiceImpl.get(USER_ID).isEnabled());

    // Re-enabling the user evicts the disabled settings from the cache
    cacheUserSettingServiceImpl.setUserEnabled(USER_ID, true);
    assertTrue(cacheUserSettingServiceImpl.get(USER_ID).isEnabled());
    assertTrue(cacheUserSettingServiceImpl.get(USER_ID).isEnabled());
  }

  @Test
  public void testGetAndRemoveUserSetting() {
    cacheUserSettingServiceImpl.get(USER_ID);
    verify(userSettingServiceImpl, times(1)).get(USER_ID);

    cacheUserSettingServiceImpl.setUserEnabled(USER_ID, true);

    cacheUserSettingServiceImpl.get(USER_ID);
    verify(userSettingServiceImpl, times(2)).get(USER_ID);
  }

  @Test
  public void testGetAndSaveUserSetting() {
    cacheUserSettingServiceImpl.get(USER_ID);
    verify(userSettingServiceImpl, times(1)).get(USER_ID);

    cacheUserSettingServiceImpl.save(userSetting);

    cacheUserSettingServiceImpl.get(USER_ID);
    verify(userSettingServiceImpl, times(2)).get(USER_ID);
  }

  /**
   * A read made while the write runs caches the settings as they were: they are
   * evicted once it is done, whichever write it is, and even when it fails.
   */
  @Test
  public void testAReadDuringAWriteIsEvictedAfterIt() {
    doAnswer(i -> cacheUserSettingServiceImpl.get(USER_ID)).when(userSettingServiceImpl).save(userSetting);
    doAnswer(i -> cacheUserSettingServiceImpl.get(USER_ID)).when(userSettingServiceImpl).saveLastReadDate(USER_ID, 1L);
    doAnswer(i -> cacheUserSettingServiceImpl.get(USER_ID)).when(userSettingServiceImpl).setUserEnabled(USER_ID, true);
    doAnswer(i -> {
      cacheUserSettingServiceImpl.get(USER_ID);
      throw new IllegalStateException("write failure");
    }).when(userSettingServiceImpl).disableChannelPlugin(USER_ID, "channel", "type");

    cacheUserSettingServiceImpl.save(userSetting);
    assertNotCached();
    cacheUserSettingServiceImpl.saveLastReadDate(USER_ID, 1L);
    assertNotCached();
    cacheUserSettingServiceImpl.setUserEnabled(USER_ID, true);
    assertNotCached();
    assertThrows(IllegalStateException.class, () -> cacheUserSettingServiceImpl.disableChannelPlugin(USER_ID, "channel", "type"));
    assertNotCached();
  }

  /** Inside a transaction, a read made before the commit is evicted once it completes */
  @Test
  public void testAReadBeforeTheCommitIsEvictedOnceTheTransactionCompletes() {
    List<Runnable> completions = new ArrayList<>();
    try (MockedStatic<TransactionCallbacks> callbacks = mockStatic(TransactionCallbacks.class)) {
      callbacks.when(() -> TransactionCallbacks.afterCompletion(any(Runnable.class))).thenAnswer(i -> completions.add(i.getArgument(0)));

      cacheUserSettingServiceImpl.save(userSetting);
    }
    cacheUserSettingServiceImpl.get(USER_ID);

    completions.forEach(Runnable::run);

    assertNotCached();
  }

  /** A load in flight when the settings are written does not cache what it read before */
  @Test
  public void testALoadInFlightDoesNotCacheWhatItReadBeforeAWrite() {
    AtomicBoolean writing = new AtomicBoolean();
    when(userSettingServiceImpl.get(USER_ID)).thenAnswer(i -> {
      if (writing.compareAndSet(false, true)) {
        cacheUserSettingServiceImpl.saveLastReadDate(USER_ID, 1L);
      }
      return userSetting;
    });

    cacheUserSettingServiceImpl.get(USER_ID);

    assertNotCached();
  }

  /** Every channel skips a recipient whose settings are null, and goes on with the others */
  @Test
  public void testSettingsThatCanNotBeLoadedAreNull() {
    when(userSettingServiceImpl.get(USER_ID)).thenThrow(new IllegalStateException("read failure"));

    assertNull(cacheUserSettingServiceImpl.get(USER_ID));
  }

  /** Another node may have changed what this one holds in its cache */
  @Test
  public void testATypeIsReadFromTheStoreWhateverTheCacheHolds() {
    userSetting.setChannelPlugins("channel", List.of("type"));
    cacheUserSettingServiceImpl.get(USER_ID);
    when(userSettingServiceImpl.isChannelPluginStoredActive(USER_ID, "channel", "type")).thenReturn(false);

    assertFalse(cacheUserSettingServiceImpl.isChannelPluginStoredActive(USER_ID, "channel", "type"));
  }

  private void assertNotCached() {
    assertNull(cacheService.getCacheInstance(CacheUserSettingServiceImpl.CACHE_NAME).get(USER_ID));
  }

}
