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
package org.exoplatform.commons.notification.lifecycle;

import org.exoplatform.commons.api.notification.NotificationContext;
import org.exoplatform.commons.api.notification.channel.template.AbstractTemplateBuilder;
import org.exoplatform.commons.api.notification.lifecycle.AbstractNotificationLifecycle;
import org.exoplatform.commons.api.notification.model.MessageInfo;
import org.exoplatform.commons.api.notification.model.NotificationInfo;
import org.exoplatform.commons.api.notification.model.UserSetting;
import org.exoplatform.commons.api.notification.plugin.config.PluginConfig;
import org.exoplatform.commons.api.notification.service.setting.PluginSettingService;
import org.exoplatform.commons.api.notification.service.setting.UserSettingService;
import org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage;
import org.exoplatform.commons.notification.channel.WebChannel;
import org.exoplatform.commons.utils.CommonsUtils;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;

public class WebLifecycle extends AbstractNotificationLifecycle {
  private static final Log LOG = ExoLogger.getLogger(WebLifecycle.class);

  @Override
  public void process(NotificationContext ctx, String... userIds) {
    NotificationInfo notification = ctx.getNotificationInfo();
    String pluginId = notification.getKey().getId();
    PluginSettingService pluginSettingService = CommonsUtils.getService(PluginSettingService.class);
    if (!pluginSettingService.isActive(WebChannel.ID, pluginId)
        || notification.isRead()) {
      return;
    }

    PluginConfig pluginConfig = pluginSettingService.getPluginConfig(pluginId);
    UserSettingService userService = CommonsUtils.getService(UserSettingService.class);
    // The notifications of all the users are prepared, then saved together
    List<NotificationInfo> notifications = new ArrayList<>(userIds.length);
    List<NotificationInfo> notificationsToStore = new ArrayList<>(userIds.length);
    PageStep preparation = new PageStep("preparing", pluginId, false);
    for (String userId : userIds) {
      try {
        UserSetting userSetting = userService.get(userId);
        if (userSetting == null
            || !userSetting.isEnabled()
            || !userSetting.isChannelGloballyActive(WebChannel.ID)
            || !userSetting.isActive(WebChannel.ID, pluginId)
            || (userSetting.isSpaceMuted(notification.getSpaceId()) && pluginConfig.isMutable())) {
          preparation.skipped();
          continue;
        }
        NotificationInfo notif = notification.clone(true).setTo(userId).setLastModifiedDate(Calendar.getInstance());
        NotificationInfo notificationToStore = prepareToStore(notif);
        notifications.add(notif);
        notificationsToStore.add(notificationToStore);
        preparation.succeeded();
      } catch (RuntimeException e) {
        preparation.failed(userId, e);
      }
    }
    preparation.end();

    boolean[] saved = saveAll(notificationsToStore, pluginId);
    sendSaved(ctx, notifications, saved, pluginId);
  }
  
  @Override
  public void process(NotificationContext ctx, String userId) {
    LOG.info("Web Notification process user: " + userId);
  }
  
  @Override
  public void store(NotificationInfo notifInfo) {
    CommonsUtils.getService(WebNotificationStorage.class).save(prepareToStore(notifInfo));
  }
  
  @Override
  public void send(NotificationContext ctx) {
    LOG.info("WEB:: Send the message by Web channel.");
  }

  private NotificationInfo prepareToStore(NotificationInfo notifInfo) {
    // Get notification to update
    AbstractTemplateBuilder builder = getChannel().getTemplateBuilder(notifInfo.getKey());
    NotificationInfo notificationToStore = builder.getNotificationToStore(notifInfo);
    notificationToStore.setOnPopOver(true);
    notificationToStore.setRead(false);
    return notificationToStore;
  }

  /**
   * Saves the notifications together and, when that fails, one by one: a user
   * whose notification can't be saved doesn't stop the others. Throws when the
   * saving fails as a whole.
   *
   * @return for each notification, whether it is saved
   */
  private boolean[] saveAll(List<NotificationInfo> notifications, String pluginId) {
    boolean[] saved = new boolean[notifications.size()];
    WebNotificationStorage storage = CommonsUtils.getService(WebNotificationStorage.class);
    try {
      storage.saveAll(notifications);
      Arrays.fill(saved, true);
    } catch (RuntimeException e) {
      LOG.warn("Error saving the web notifications of {} users, saving them one by one", notifications.size(), e);
      PageStep saving = new PageStep("saving", pluginId, true);
      for (int i = 0; i < saved.length; i++) {
        try {
          storage.saveAll(List.of(notifications.get(i)));
          saved[i] = true;
          saving.succeeded();
        } catch (RuntimeException userError) {
          saving.failed(notifications.get(i).getTo(), userError);
        }
      }
      saving.end();
    }
    return saved;
  }

  private void sendSaved(NotificationContext ctx, List<NotificationInfo> notifications, boolean[] saved, String pluginId) {
    PageStep sending = new PageStep("sending", pluginId, false);
    for (int i = 0; i < notifications.size(); i++) {
      if (saved[i]) {
        NotificationInfo notif = notifications.get(i);
        try {
          buildAndDispatch(ctx, notif);
          sending.succeeded();
        } catch (RuntimeException e) {
          sending.failed(notif.getTo(), e);
        }
      }
    }
    sending.end();
  }

  private void buildAndDispatch(NotificationContext ctx, NotificationInfo notif) {
    //build message
    ctx.setNotificationInfo(notif);
    MessageInfo msg = buildMessageInfo(ctx);
    if (msg == null) {
      CommonsUtils.getService(WebNotificationStorage.class).remove(notif.getId());
      return;
    }

    ctx.append(WebChannel.MESSAGE_INFO, msg);
    ctx.value(WebChannel.MESSAGE_INFO).setId(notif.getId());
    //send
    getChannel().dispatch(ctx, notif.getTo());
  }

  /**
   * Builds the message inform from the notification context.
   * 
   * @param ctx
   * @return
   */
  private MessageInfo buildMessageInfo(NotificationContext ctx) {
    AbstractTemplateBuilder builder = getChannel().getTemplateBuilder(ctx.getNotificationInfo().getKey());
    return builder.buildMessage(ctx);
  }

  /**
   * Follows one step over the receivers of a page, to tell a failure of some of
   * them, which are logged and left out, from a failure of the step itself,
   * which is thrown so that the channel isn't given the next pages. The step
   * fails as a whole when it fails for three receivers before it succeeds for
   * one, or when it fails for every receiver of the page. What the page saved
   * stays saved when the sending fails: its receivers find it in their list.
   */
  private static final class PageStep {

    private static final int MAX_FAILURES_WITHOUT_SUCCESS = 3;

    private final String     action;

    private final String     pluginId;

    private boolean          stackTraceLogged;

    private int              successes;

    private int              skips;

    private int              failures;

    private RuntimeException lastError;

    private PageStep(String action, String pluginId, boolean stackTraceLogged) {
      this.action = action;
      this.pluginId = pluginId;
      this.stackTraceLogged = stackTraceLogged;
    }

    private void succeeded() {
      successes++;
    }

    /** A receiver left out by their settings: neither a success nor a failure */
    private void skipped() {
      skips++;
    }

    private void failed(String userId, RuntimeException error) {
      if (stackTraceLogged) {
        LOG.warn("Error {} the web notification of plugin '{}' for user {}: {}", action, pluginId, userId, error.toString());
      } else {
        LOG.warn("Error {} the web notification of plugin '{}' for user {}", action, pluginId, userId, error);
        stackTraceLogged = true;
      }
      lastError = error;
      failures++;
      if (successes == 0 && failures == MAX_FAILURES_WITHOUT_SUCCESS) {
        throw error;
      }
    }

    private void end() {
      if (successes == 0 && skips == 0 && lastError != null) {
        throw lastError;
      }
    }

  }

}
