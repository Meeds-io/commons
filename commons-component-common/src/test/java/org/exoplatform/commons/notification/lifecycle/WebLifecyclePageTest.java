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
package org.exoplatform.commons.notification.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.exoplatform.commons.api.notification.NotificationContext;
import org.exoplatform.commons.api.notification.channel.AbstractChannel;
import org.exoplatform.commons.api.notification.channel.template.AbstractTemplateBuilder;
import org.exoplatform.commons.api.notification.model.MessageInfo;
import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.UserSetting;
import org.exoplatform.commons.api.notification.plugin.config.PluginConfig;
import org.exoplatform.commons.api.notification.service.setting.PluginSettingService;
import org.exoplatform.commons.api.notification.service.setting.UserSettingService;
import org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage;
import org.exoplatform.commons.notification.channel.WebChannel;
import org.exoplatform.commons.notification.impl.NotificationContextImpl;
import org.exoplatform.commons.utils.CommonsUtils;

class WebLifecyclePageTest {

  private static final String           PLUGIN_ID  = "pluginId";

  private final WebNotificationStorage  storage    = mock(WebNotificationStorage.class);

  private final AbstractTemplateBuilder builder    = mock(AbstractTemplateBuilder.class);

  private final AbstractChannel         channel    = mock(AbstractChannel.class);

  private final List<String>            dispatched = new ArrayList<>();

  private final List<List<String>>      saves      = new ArrayList<>();

  private Set<String>                   leftOut    = Set.of();

  @BeforeEach
  void setUp() {
    when(channel.getTemplateBuilder(any())).thenReturn(builder);
    doAnswer(invocation -> dispatched.add(invocation.getArgument(1)))
        .when(channel)
        .dispatch(any(NotificationContext.class), anyString());
    when(builder.getNotificationToStore(any())).thenAnswer(invocation -> invocation.getArgument(0));
    when(builder.buildMessage(any())).thenReturn(new MessageInfo());
    doAnswer(invocation -> saves.add(receivers(invocation.getArgument(0)))).when(storage).saveAll(anyList());
  }

  @Test
  void theNotificationsOfAPageAreSavedTogetherThenDispatchedInOrder() {
    process("john", "mary", "demo");

    assertEquals(List.of(List.of("john", "mary", "demo")), saves);
    assertEquals(List.of("john", "mary", "demo"), dispatched);
  }

  @Test
  void whenThePageCannotBeSavedEachUserIsSavedAlone() {
    doAnswer(invocation -> {
      List<String> users = receivers(invocation.getArgument(0));
      saves.add(users);
      if (users.contains("mary")) {
        throw new IllegalStateException("The notification of mary can't be saved");
      }
      return null;
    }).when(storage).saveAll(anyList());

    process("john", "mary", "demo");

    assertEquals(List.of(List.of("john", "mary", "demo"), List.of("john"), List.of("mary"), List.of("demo")), saves);
    assertEquals(List.of("john", "demo"), dispatched);
  }

  @Test
  void aFirstUserWhoseNotificationCannotBeSavedDoesNotStopTheOthers() {
    failToSave("john");

    process("john", "mary", "demo");

    assertEquals(List.of(List.of("john", "mary", "demo"), List.of("john"), List.of("mary"), List.of("demo")), saves);
    assertEquals(List.of("mary", "demo"), dispatched);
  }

  @Test
  void aStorageThatAlwaysFailsFailsTheChannelAfterThreeUsers() {
    failToSave("john", "mary", "demo", "root");

    assertThrows(IllegalStateException.class, () -> process("john", "mary", "demo", "root"));

    assertEquals(List.of(List.of("john", "mary", "demo", "root"), List.of("john"), List.of("mary"), List.of("demo")), saves);
    assertEquals(List.of(), dispatched);
  }

  @Test
  void aPageNobodyOfWhichCanBeSavedFailsTheChannel() {
    failToSave("john");

    assertThrows(IllegalStateException.class, () -> process("john"));

    assertEquals(List.of(List.of("john"), List.of("john")), saves);
  }

  @Test
  void aPreparationThatAlwaysFailsFailsTheChannelAfterThreeUsers() {
    when(builder.getNotificationToStore(any())).thenThrow(new IllegalStateException("Nothing can be stored"));

    assertThrows(IllegalStateException.class, () -> process("john", "mary", "demo", "root"));

    verify(builder, times(3)).getNotificationToStore(any());
    verify(storage, never()).saveAll(anyList());
  }

  @Test
  void aFailureAmongUsersLeftOutByTheirSettingsDoesNotFailTheChannel() {
    leftOut = Set.of("john", "demo");
    when(builder.getNotificationToStore(any())).thenThrow(new IllegalStateException("Nothing to store for mary"));

    process("john", "mary", "demo");

    assertEquals(List.of(), dispatched);
  }

  @Test
  void aUserWhoseMessageCannotBeBuiltDoesNotStopTheOthers() {
    when(builder.buildMessage(any())).thenAnswer(invocation -> {
      NotificationContext context = invocation.getArgument(0);
      if ("john".equals(context.getNotificationInfo().getTo())) {
        throw new IllegalStateException("No message for john");
      }
      return new MessageInfo();
    });

    process("john", "mary", "demo");

    assertEquals(List.of("mary", "demo"), dispatched);
  }

  @Test
  void messagesThatNeverBuildFailTheChannelAfterThreeUsers() {
    when(builder.buildMessage(any())).thenThrow(new IllegalStateException("No message"));

    assertThrows(IllegalStateException.class, () -> process("john", "mary", "demo", "root"));

    verify(builder, times(3)).buildMessage(any());
  }

  @Test
  void aUserWhoseNotificationCannotBePreparedDoesNotStopTheOthers() {
    when(builder.getNotificationToStore(any())).thenAnswer(invocation -> {
      NotificationInfo notification = invocation.getArgument(0);
      if ("mary".equals(notification.getTo())) {
        throw new IllegalStateException("Nothing to store for mary");
      }
      return notification;
    });

    process("john", "mary", "demo");

    assertEquals(List.of(List.of("john", "demo")), saves);
    assertEquals(List.of("john", "demo"), dispatched);
  }

  @Test
  void aNotificationWithoutMessageIsRemovedAndNotDispatched() {
    doAnswer(invocation -> {
      List<NotificationInfo> notifications = invocation.getArgument(0);
      notifications.forEach(notification -> notification.setId("id-" + notification.getTo()));
      return null;
    }).when(storage).saveAll(anyList());
    when(builder.buildMessage(any())).thenAnswer(invocation -> {
      NotificationContext context = invocation.getArgument(0);
      return "mary".equals(context.getNotificationInfo().getTo()) ? null : new MessageInfo();
    });

    process("john", "mary");

    verify(storage).remove("id-mary");
    assertEquals(List.of("john"), dispatched);
  }

  private void process(String... userIds) {
    PluginSettingService pluginSettingService = mock(PluginSettingService.class);
    when(pluginSettingService.isActive(WebChannel.ID, PLUGIN_ID)).thenReturn(true);
    when(pluginSettingService.getPluginConfig(PLUGIN_ID)).thenReturn(new PluginConfig());
    UserSettingService userSettingService = mock(UserSettingService.class);
    UserSetting userSetting = new UserSetting();
    userSetting.setChannelActive(WebChannel.ID);
    userSetting.setChannelPlugins(WebChannel.ID, List.of(PLUGIN_ID));
    when(userSettingService.get(anyString()))
        .thenAnswer(invocation -> leftOut.contains(invocation.getArgument(0)) ? null : userSetting);
    WebLifecycle lifecycle = new WebLifecycle();
    lifecycle.setChannel(channel);

    try (MockedStatic<CommonsUtils> commonsUtils = mockStatic(CommonsUtils.class)) {
      commonsUtils.when(() -> CommonsUtils.getService(PluginSettingService.class)).thenReturn(pluginSettingService);
      commonsUtils.when(() -> CommonsUtils.getService(UserSettingService.class)).thenReturn(userSettingService);
      commonsUtils.when(() -> CommonsUtils.getService(WebNotificationStorage.class)).thenReturn(storage);
      NotificationContext ctx = NotificationContextImpl.cloneInstance()
                                                       .setNotificationInfo(NotificationInfo.instance().key(PLUGIN_ID));
      lifecycle.process(ctx, userIds);
    }
  }

  /** Makes each save that holds one of the users fail */
  private void failToSave(String... userIds) {
    Set<String> failing = Set.of(userIds);
    doAnswer(invocation -> {
      List<String> users = receivers(invocation.getArgument(0));
      saves.add(users);
      if (users.stream().anyMatch(failing::contains)) {
        throw new IllegalStateException("The notifications of " + users + " can't be saved");
      }
      return null;
    }).when(storage).saveAll(anyList());
  }

  private static List<String> receivers(List<NotificationInfo> notifications) {
    return notifications.stream().map(NotificationInfo::getTo).toList();
  }

}
