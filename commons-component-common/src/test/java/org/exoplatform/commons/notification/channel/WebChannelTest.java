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
package org.exoplatform.commons.notification.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.exoplatform.commons.api.notification.NotificationContext;
import org.exoplatform.commons.api.notification.model.MessageInfo;
import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage;
import org.exoplatform.commons.notification.impl.NotificationContextImpl;
import org.exoplatform.commons.utils.CommonsUtils;
import org.exoplatform.ws.frameworks.cometd.ContinuationService;

class WebChannelTest {

  private final WebNotificationStorage storage      = mock(WebNotificationStorage.class);

  private final ContinuationService    continuation = mock(ContinuationService.class);

  private final MessageInfo            message      = new MessageInfo().body("The message");

  @Test
  void theBadgeNumberIsNotReadForAUserWhoIsNotConnected() {
    NotificationInfo notification = dispatch(false);

    verify(storage, never()).getNumberOnBadge(anyString());
    verify(continuation, never()).sendMessage(anyString(), anyString(), any());
    assertEquals("The message", notification.getTitle());
  }

  @Test
  void aConnectedUserReceivesTheMessageWithTheBadgeNumber() {
    when(storage.getNumberOnBadge("john")).thenReturn(3);

    NotificationInfo notification = dispatch(true);

    assertEquals(3, message.getNumberOnBadge());
    verify(continuation).sendMessage(eq("john"), anyString(), any());
    assertEquals("The message", notification.getTitle());
  }

  private NotificationInfo dispatch(boolean connected) {
    when(continuation.isPresent("john")).thenReturn(connected);
    NotificationInfo notification = NotificationInfo.instance().setTo("john");

    try (MockedStatic<CommonsUtils> commonsUtils = mockStatic(CommonsUtils.class)) {
      commonsUtils.when(() -> CommonsUtils.getService(ContinuationService.class)).thenReturn(continuation);
      commonsUtils.when(() -> CommonsUtils.getService(WebNotificationStorage.class)).thenReturn(storage);
      NotificationContext ctx = NotificationContextImpl.cloneInstance().setNotificationInfo(notification);
      ctx.append(WebChannel.MESSAGE_INFO, message);
      new WebChannel().dispatch(ctx, "john");
    }
    return notification;
  }

}
