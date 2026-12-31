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
package org.exoplatform.jpa.notifications.web.impl;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.PersistenceException;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.mockito.Mockito;

import org.exoplatform.commons.api.notification.model.*;
import org.exoplatform.commons.api.notification.service.setting.UserSettingService;
import org.exoplatform.commons.notification.BaseNotificationTestCase;
import org.exoplatform.commons.notification.impl.jpa.web.JPAWebNotificationStorage;
import org.exoplatform.commons.notification.impl.jpa.web.dao.*;
import org.exoplatform.commons.notification.impl.jpa.web.entity.WebNotifEntity;
import org.exoplatform.commons.notification.impl.jpa.web.entity.WebUsersEntity;
import org.exoplatform.commons.notification.plugin.PluginTest;
import org.exoplatform.commons.persistence.impl.EntityManagerHolder;
import org.exoplatform.commons.persistence.impl.EntityManagerService;
import org.exoplatform.services.listener.Event;
import org.exoplatform.services.listener.Listener;
import org.exoplatform.services.listener.ListenerService;
import org.exoplatform.services.security.ConversationState;
import org.exoplatform.services.security.Identity;

import static org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage.NOTIFICATION_WEB_BADGE_UPDATED_EVENT;
import static org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage.NOTIFICATION_WEB_CREATED_EVENT;
import static org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage.NOTIFICATION_WEB_DELETED_EVENT;
import static org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage.NOTIFICATION_WEB_READ_EVENT;
import static org.exoplatform.commons.api.notification.service.storage.WebNotificationStorage.NOTIFICATION_WEB_SAVED_EVENT;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

public class JPAWebNotificationStorageTest extends BaseNotificationTestCase {

  /** Shared by the single badge listener registered for this class. */
  private static final List<String>  BADGE_NOTIFIED_USERS = new ArrayList<>();

  private static boolean            badgeListenerRegistered;

  /** Shared by the single deletion listener registered for this class. */
  private static final List<String>  DELETED_NOTIFICATION_IDS = new ArrayList<>();

  private static boolean             deletedListenerRegistered;

  /** The events of the saved notifications, shared by the single listener */
  private static final List<String>  SAVE_ANNOUNCEMENTS = new ArrayList<>();

  private static boolean             saveListenerRegistered;

  private static boolean            readListenerRegistered;

  private JPAWebNotificationStorage webNotificationStorage;

  private WebNotifDAO               webNotifDAO;

  private WebUsersDAO               webUsersDAO;

  private WebParamsDAO              webParamsDAO;

  @Override
  public void setUp() throws Exception {
    super.setUp();
    webNotificationStorage = getService(JPAWebNotificationStorage.class);
    webNotifDAO = getService(WebNotifDAO.class);
    webUsersDAO = getService(WebUsersDAO.class);
    webParamsDAO = getService(WebParamsDAO.class);
  }

  @Override
  public void tearDown() throws Exception {
    webParamsDAO.deleteAll();
    webUsersDAO.deleteAll();
    restartTransaction();
    webNotifDAO.deleteAll();
    super.tearDown();
  }

  public void testSaveWebNotification() throws Exception {
    String userId = "root";
    userIds.add(userId);
    NotificationInfo info = makeWebNotificationInfo(userId);
    webNotificationStorage.save(info);
    //
    assertEquals(1, webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10).size());
  }

  public void testMarkRead() throws Exception {
    String userId = "root";
    userIds.add(userId);
    NotificationInfo info = makeWebNotificationInfo(userId);
    webNotificationStorage.save(info);
    List<NotificationInfo> list = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10);
    assertEquals(1, list.size());
    NotificationInfo notif = list.get(0);
    assertFalse(notif.isRead());
    //
    webNotificationStorage.markRead(notif.getId());
    //
    notif = webNotificationStorage.get(notif.getId());
    assertTrue(notif.isRead());
  }

  public void testMarkReadAll() throws Exception {
    String userId = "demo";
    userIds.add(userId);
    for (int i = 0; i < 10; i++) {
      NotificationInfo info = makeWebNotificationInfo(userId);
      webNotificationStorage.save(info);
    }
    List<NotificationInfo> list = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10);
    assertEquals(10, list.size());
    for (NotificationInfo notif : list) {
      assertFalse(notif.isRead());
    }
    ConversationState.setCurrent(new ConversationState(new Identity(userId)));
    //
    webNotificationStorage.markAllRead(userId);
    //
    EntityManagerHolder.get().clear();
    list = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10);
    assertEquals(10, list.size());
    //
    for (NotificationInfo notif : list) {
      assertTrue(notif.isRead());
    }
  }

  public void testUpdateJPANotification() throws Exception {
    String userId = "john";
    NotificationInfo info = makeWebNotificationInfo(userId);
    webNotificationStorage.save(info);
    NotificationInfo got = webNotificationStorage.get(info.getId());
    assertEquals("The title", got.getTitle());
    long lastUpdatedTime = got.getLastModifiedDate();

    // update and move top, the lastUpdatedTime will be modified
    got = makeWebNotificationInfo(userId);
    got.setTitle("new title");
    got.setId(info.getId());
    // wait 1 millisecond to not have same updated timestamp
    Thread.sleep(1);
    webNotificationStorage.update(got, true);
    restartTransaction();

    got = webNotificationStorage.get(got.getId());
    assertEquals("new title", got.getTitle());
    assertFalse(got.getLastModifiedDate() + " should have been modified and not equal anymore to " + lastUpdatedTime,
                lastUpdatedTime == got.getLastModifiedDate());

    // update but don't move top, the lastUpdatedTime will not be modified
    lastUpdatedTime = got.getLastModifiedDate();
    got.setTitle("new new title");
    webNotificationStorage.update(got, false);
    got = webNotificationStorage.get(got.getId());
    assertEquals("new new title", got.getTitle());
    assertTrue(got.getLastModifiedDate() + " should equal to " + lastUpdatedTime, lastUpdatedTime == got.getLastModifiedDate());
  }

  public void testGetNumberOnBadge() throws Exception {
    String userId = "root";
    userIds.add(userId);
    NotificationInfo webNotificationInfo = makeWebNotificationInfo(userId);
    webNotificationStorage.save(webNotificationInfo);
    assertEquals(1, webNotificationStorage.getNumberOnBadge(userId));
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    assertEquals(2, webNotificationStorage.getNumberOnBadge(userId));
    for (int i = 0; i < 10; ++i) {
      webNotificationStorage.save(makeWebNotificationInfo(userId));
    }
    assertEquals(12, webNotificationStorage.getNumberOnBadge(userId));

    Map<String, Integer> badgeByPlugin = webNotificationStorage.countUnreadByPlugin(userId);
    assertEquals(1, badgeByPlugin.size());
    assertEquals(12, badgeByPlugin.get(webNotificationInfo.getKey().getId()).intValue());

    webNotificationStorage.resetNumberOnBadge(userId);
    assertEquals(0, webNotificationStorage.getNumberOnBadge(userId));

    badgeByPlugin = webNotificationStorage.countUnreadByPlugin(userId);
    assertEquals(1, badgeByPlugin.size());

    webNotificationStorage.markAllRead(Collections.singletonList("fake"), userId);
    badgeByPlugin = webNotificationStorage.countUnreadByPlugin(userId);
    assertEquals(1, badgeByPlugin.size());

    webNotificationStorage.markAllRead(Collections.singletonList(webNotificationInfo.getKey().getId()), userId);
    badgeByPlugin = webNotificationStorage.countUnreadByPlugin(userId);
    assertTrue(badgeByPlugin.isEmpty());
  }

  public void testGetNewMessage() {
    //
    String userId = "root";
    userIds.add(userId);
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    //
    assertEquals(1, webNotificationStorage.getNumberOnBadge(userId));
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    assertEquals(2, webNotificationStorage.getNumberOnBadge(userId));
    for (int i = 0; i < 10; ++i) {
      webNotificationStorage.save(makeWebNotificationInfo(userId));
    }
    //
    List<NotificationInfo> list = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 15);
    assertEquals(12, list.size());
    //
    assertEquals(12, webNotificationStorage.getNumberOnBadge(userId));
    //
    webNotificationStorage.resetNumberOnBadge(userId);
    //
    assertEquals(0, webNotificationStorage.getNumberOnBadge(userId));
  }

  public void testResetNumberOnBadgeUsesOneStatementWhateverTheNumberOfNotifications() {
    saveNotifications("badge-mary", 3);
    saveNotifications("badge-john", 1);
    assertEquals(1, statementsOf(() -> webNotificationStorage.resetNumberOnBadge("badge-john")));
    assertEquals(0, webNotificationStorage.getNumberOnBadge("badge-john"));

    saveNotifications("badge-john", 50);
    assertEquals(50, webNotificationStorage.getNumberOnBadge("badge-john"));
    assertEquals(1, statementsOf(() -> webNotificationStorage.resetNumberOnBadge("badge-john")));

    assertEquals(0, webNotificationStorage.getNumberOnBadge("badge-john"));
    assertEquals(3, webNotificationStorage.getNumberOnBadge("badge-mary"));
  }

  public void testResetNumberOnBadgeAnnouncesOnlyAChange() {
    saveNotifications("badge-john", 2);
    List<String> announcements = listenToSaves();

    webNotificationStorage.resetNumberOnBadge("badge-john");
    // raised once, and outside a transaction
    assertEquals(List.of(NOTIFICATION_WEB_BADGE_UPDATED_EVENT + " badge-john null false"), announcements);

    announcements.clear();
    assertEquals(0, webUsersDAO.resetNumberOnBadge("badge-john"));
    webNotificationStorage.resetNumberOnBadge("badge-john");
    webNotificationStorage.resetNumberOnBadge("badge-nobody");
    assertTrue(announcements.isEmpty());
  }

  public void testResetNumberOnBadgeByPluginsKeepsTheOtherNotificationsCounted() {
    saveNotifications("badge-john", 3);
    saveNotifications("badge-mary", 2);
    webNotificationStorage.save(makeWebNotificationInfo("badge-john").key(new PluginKey("otherPlugin")));
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.resetNumberOnBadge(List.of("unknownPlugin"), "badge-john");
    assertTrue(notifiedUsers.isEmpty());
    assertEquals(4, webNotificationStorage.getNumberOnBadge("badge-john"));

    assertEquals(1,
                 statementsOf(() -> webNotificationStorage.resetNumberOnBadge(List.of(PluginTest.ID), "badge-john")));

    assertEquals(1, webNotificationStorage.getNumberOnBadge("badge-john"));
    assertEquals(2, webNotificationStorage.getNumberOnBadge("badge-mary"));
    assertEquals(List.of("badge-john"), notifiedUsers);
  }

  public void testMarkReadByPluginsUsesOneUpdateWhateverTheNumberOfNotifications() {
    saveNotifications("read-john", 3);
    saveNotifications("read-mary", 50);

    // one read of the ids and one update
    assertEquals(2, statementsOf(() -> webNotificationStorage.markAllRead(List.of(PluginTest.ID), "read-john")));
    assertEquals(2, statementsOf(() -> webNotificationStorage.markAllRead(List.of(PluginTest.ID), "read-mary")));

    assertTrue(webNotificationStorage.countUnreadByPlugin("read-john").isEmpty());
    assertTrue(webNotificationStorage.countUnreadByPlugin("read-mary").isEmpty());
    assertEquals(0, webNotificationStorage.getNumberOnBadge("read-mary"));
  }

  public void testMarkReadByPluginsChangesAndAnnouncesTheUnreadNotificationsOfThosePluginsOnly() {
    // read, and still counted in the badge number
    saveNotifications("read-john", 1);
    webUsersDAO.markAllRead("read-john");
    List<String> readIds = idsOf("read-john");
    saveNotifications("read-john", 2);
    saveNotifications("read-mary", 1);
    List<String> unreadIds = idsOf("read-john").stream().filter(id -> !readIds.contains(id)).toList();
    webNotificationStorage.save(makeWebNotificationInfo("read-john").key(new PluginKey("otherPlugin")));
    List<String> announcements = listenToReads();

    webNotificationStorage.markAllRead(List.of(PluginTest.ID), "read-john");

    assertEquals(3, announcements.size());
    assertEquals(unreadIds.stream()
                          .map(id -> NOTIFICATION_WEB_READ_EVENT + " " + id + " false")
                          .collect(Collectors.toSet()),
                 new HashSet<>(announcements.subList(0, 2)));
    assertEquals(NOTIFICATION_WEB_BADGE_UPDATED_EVENT + " read-john null false", announcements.get(2));
    assertEquals(Map.of("otherPlugin", 1), webNotificationStorage.countUnreadByPlugin("read-john"));
    assertEquals(2, webNotificationStorage.getNumberOnBadge("read-john"));
    assertEquals(Map.of(PluginTest.ID, 1), webNotificationStorage.countUnreadByPlugin("read-mary"));
    assertEquals(1, webNotificationStorage.getNumberOnBadge("read-mary"));

    announcements.clear();
    webNotificationStorage.markAllRead(List.of(PluginTest.ID), "read-john");
    assertTrue(announcements.isEmpty());
  }

  public void testANotificationArrivingWhileTheyAreMarkedAsReadStaysUnread() {
    saveNotifications("late-john", 2);
    WebUsersDAO dao = Mockito.spy(webUsersDAO);
    Mockito.doAnswer(invocation -> {
      Object ids = invocation.callRealMethod();
      // arrives after the ids are read, before the update
      webNotificationStorage.save(makeWebNotificationInfo("late-john"));
      return ids;
    }).when(dao).findUnreadIdsByUserAndPlugins(Mockito.anyList(), Mockito.anyString());

    storageOn(dao).markAllRead(List.of(PluginTest.ID), "late-john");

    assertEquals(Map.of(PluginTest.ID, 1), webNotificationStorage.countUnreadByPlugin("late-john"));
    assertEquals(1, webNotificationStorage.getNumberOnBadge("late-john"));
  }

  public void testMarkAsReadByIdsWritesOneStatementPerSliceOfAThousand() {
    saveNotifications("slice-john", 3);
    List<String> saved = idsOf("slice-john");
    // one row in each of three slices, among ids of no row
    List<Long> ids = new ArrayList<>(LongStream.rangeClosed(1, 2001).mapToObj(i -> -i).toList());
    ids.set(0, Long.parseLong(saved.get(0)));
    ids.set(1000, Long.parseLong(saved.get(1)));
    ids.set(2000, Long.parseLong(saved.get(2)));

    assertEquals(3, statementsOf(() -> webUsersDAO.markAsReadByIds(ids)));

    assertTrue(webNotificationStorage.countUnreadByPlugin("slice-john").isEmpty());
    assertEquals(0, webNotificationStorage.getNumberOnBadge("slice-john"));
  }

  public void testAFailingSliceLeavesEveryNotificationUnread() {
    saveNotifications("fail-john", 2);
    // fails when the second slice is taken, once the first one is written
    List<Long> ids = new ArrayList<>() {
      @Override
      public List<Long> subList(int fromIndex, int toIndex) {
        if (fromIndex > 0) {
          throw new IllegalStateException("The second slice fails");
        }
        return super.subList(fromIndex, toIndex);
      }
    };
    idsOf("fail-john").forEach(id -> ids.add(Long.parseLong(id)));
    // ids of no row, so that there is a second slice
    LongStream.rangeClosed(1, 1000).forEach(i -> ids.add(-i));
    WebUsersDAO dao = Mockito.spy(webUsersDAO);
    Mockito.doReturn(ids).when(dao).findUnreadIdsByUserAndPlugins(Mockito.anyList(), Mockito.anyString());
    JPAWebNotificationStorage storage = storageOn(dao);
    List<String> announcements = listenToReads();

    assertThrows(IllegalStateException.class, () -> storage.markAllRead(List.of(PluginTest.ID), "fail-john"));

    assertTrue(announcements.isEmpty());
    assertEquals(Map.of(PluginTest.ID, 2), webNotificationStorage.countUnreadByPlugin("fail-john"));
    assertEquals(2, webNotificationStorage.getNumberOnBadge("fail-john"));
  }

  public void testBulkUpdatesLeaveANullFlagAlone() {
    saveNotifications("null-john", 3);
    List<String> ids = idsOf("null-john");
    long notCounted = Long.parseLong(ids.get(0));
    long notRead = Long.parseLong(ids.get(1));
    try {
      updateNatively("UPDATE NTF_WEB_NOTIFS_USERS SET RESET_NUMBER_BADGE = NULL WHERE WEB_NOTIFS_USERS_ID = ?1", notCounted);
      updateNatively("UPDATE NTF_WEB_NOTIFS_USERS SET IS_READ = NULL WHERE WEB_NOTIFS_USERS_ID = ?1", notRead);

      webNotificationStorage.resetNumberOnBadge(List.of(PluginTest.ID), "null-john");
      assertEquals(1,
                   countNatively("SELECT COUNT(*) FROM NTF_WEB_NOTIFS_USERS WHERE WEB_NOTIFS_USERS_ID = ?1 AND RESET_NUMBER_BADGE IS NULL",
                                 notCounted));
      webNotificationStorage.resetNumberOnBadge("null-john");
      assertEquals(1,
                   countNatively("SELECT COUNT(*) FROM NTF_WEB_NOTIFS_USERS WHERE WEB_NOTIFS_USERS_ID = ?1 AND RESET_NUMBER_BADGE IS NULL",
                                 notCounted));

      List<String> announcements = listenToReads();
      webNotificationStorage.markAllRead(List.of(PluginTest.ID), "null-john");
      assertEquals(3, announcements.size());
      assertFalse(announcements.contains(NOTIFICATION_WEB_READ_EVENT + " " + notRead + " false"));
      assertEquals(1,
                   countNatively("SELECT COUNT(*) FROM NTF_WEB_NOTIFS_USERS WHERE WEB_NOTIFS_USERS_ID = ?1 AND IS_READ IS NULL",
                                 notRead));
    } finally {
      // a null flag can't be loaded into the entity, which the clean up does
      updateNatively("UPDATE NTF_WEB_NOTIFS_USERS SET IS_READ = FALSE, RESET_NUMBER_BADGE = FALSE WHERE RECEIVER = ?1",
                     "null-john");
    }
  }

  public void testSpecialUserNameToGetMessage() throws Exception {
    // Test with methods: getUnreadNotification, getNewMessage and remove
    String userId = "don't_blink_polarity";
    userIds.add(userId);
    Calendar cal = Calendar.getInstance();
    cal.setTimeInMillis(cal.getTimeInMillis() - 3 * 86400000l);
    //
    webNotificationStorage.save(makeWebNotificationInfo(userId).setDateCreated(cal).setLastModifiedDate(cal));

    EntityManagerHolder.get().clear();

    NotificationInfo unreadNotification = webNotificationStorage.getUnreadNotification(PluginTest.ID, "TheActivityId", userId);
    assertNotNull(unreadNotification);
    assertEquals(PluginTest.ID, unreadNotification.getKey().getId());
    assertEquals(1, webNotificationStorage.getNumberOnBadge(userId));
    assertTrue(webNotificationStorage.remove(userId, 86400));
    //
    assertEquals(0, webNotificationStorage.getNumberOnBadge(userId));
  }

  public void testGetNotificationsByTypeAndParams() {
    String userId = "toto";
    userIds.add(userId);
    NotificationInfo info = makeWebNotificationInfo(userId);
    webNotificationStorage.save(info);
    WebNotificationFilter referenceFilter = new WebNotificationFilter(userId);
    referenceFilter.setParameter("activityId", "TheActivityId");
    referenceFilter.setPluginKey(new PluginKey(PluginTest.ID));
    List<NotificationInfo> gotList = webNotificationStorage.get(referenceFilter, 0, 10);
    //
    // Test fake parameter value
    WebNotificationFilter fakeParameterFilter = new WebNotificationFilter(userId);
    fakeParameterFilter.setParameter("activityId", "fake");
    PluginKey pluginKey = new PluginKey(PluginTest.ID);
    fakeParameterFilter.setPluginKey(pluginKey);
    // Test fake plugin key
    WebNotificationFilter fakePluginFilter = new WebNotificationFilter(userId);
    fakePluginFilter.setParameter("activityId", "TheActivityId");
    fakePluginFilter.setPluginKey(new PluginKey("FakePluginId"));

    // not found because of fake plugin key
    assertEquals(0, webNotificationStorage.get(fakePluginFilter, 0, 10).size());
    // not removed because of fake parameter value
    assertEquals(0, webNotificationStorage.get(fakeParameterFilter, 0, 10).size());
    // success get
    assertEquals(1, webNotificationStorage.get(referenceFilter, 0, 10).size());
    assertEquals(info.getId(), gotList.get(0).getId());
  }

  public void testSaveAnnouncesTheRecipientOfANewNotificationOnly() {
    NotificationInfo notification = makeWebNotificationInfo("page-john");
    List<String> announcements = listenToSaves();

    webNotificationStorage.save(notification);

    String created = NOTIFICATION_WEB_CREATED_EVENT + " " + notification.getId() + " page-john ";
    assertEquals(1, announcements.stream().filter(a -> a.startsWith(created)).count());

    announcements.clear();
    EntityManagerHolder.get().clear();
    webNotificationStorage.update(notification, false);

    assertTrue(announcements.stream().anyMatch(a -> a.startsWith(NOTIFICATION_WEB_SAVED_EVENT + " ")));
    assertTrue(announcements.stream().noneMatch(a -> a.startsWith(NOTIFICATION_WEB_CREATED_EVENT + " ")));
  }

  public void testSaveAllWritesAPageInOneTransactionAndAnnouncesItOnceCommitted() {
    List<NotificationInfo> notifications = List.of(makeWebNotificationInfo("page-john"),
                                                   makeWebNotificationInfo("page-mary"),
                                                   makeWebNotificationInfo("page-demo"));
    List<String> announcements = listenToSaves();
    Statistics statistics = hibernateStatistics();
    statistics.clear();
    try {
      webNotificationStorage.saveAll(notifications);

      assertEquals(1, statistics.getTransactionCount());
    } finally {
      statistics.setStatisticsEnabled(false);
    }
    List<String> expected = new ArrayList<>();
    for (NotificationInfo notification : notifications) {
      expected.add(NOTIFICATION_WEB_SAVED_EVENT + " " + notification.getId() + " true false");
      expected.add(NOTIFICATION_WEB_CREATED_EVENT + " " + notification.getId() + " " + notification.getTo() + " false");
      expected.add(NOTIFICATION_WEB_BADGE_UPDATED_EVENT + " " + notification.getTo() + " null false");
    }
    assertEquals(expected, announcements);
  }

  public void testSaveAllWritesTheSameRowsAsSave() {
    NotificationInfo saved = makeWebNotificationInfo("page-john");
    webNotificationStorage.save(saved);
    NotificationInfo savedInAPage = makeWebNotificationInfo("page-john");
    webNotificationStorage.saveAll(List.of(savedInAPage));
    EntityManagerHolder.get().clear();

    assertEquals(describe(webNotificationStorage.get(saved.getId())),
                 describe(webNotificationStorage.get(savedInAPage.getId())));
  }

  public void testSaveAllKeepsAnUpdateAnUpdate() {
    NotificationInfo notification = makeWebNotificationInfo("page-john");
    webNotificationStorage.save(notification);
    EntityManagerHolder.get().clear();
    NotificationInfo update = makeWebNotificationInfo("page-john");
    update.setId(notification.getId());
    update.setUpdate(true);
    update.setTitle("new title");
    List<String> announcements = listenToSaves();

    webNotificationStorage.saveAll(List.of(update, makeWebNotificationInfo("page-mary")));

    assertEquals(notification.getId(), update.getId());
    assertTrue(announcements.contains(NOTIFICATION_WEB_SAVED_EVENT + " " + notification.getId() + " false false"));
    assertEquals(1, announcements.stream().filter(a -> a.startsWith(NOTIFICATION_WEB_CREATED_EVENT + " ")).count());
    EntityManagerHolder.get().clear();
    assertEquals(1, webNotificationStorage.get(new WebNotificationFilter("page-john"), 0, 10).size());
    assertEquals("new title", webNotificationStorage.get(notification.getId()).getTitle());
  }

  public void testSaveAllWritesNothingWhenANotificationFails() {
    NotificationInfo first = makeWebNotificationInfo("page-john");
    String givenId = first.getId();
    NotificationInfo failing = makeWebNotificationInfo("page-mary");
    failing.setId("not-a-number");
    List<String> announcements = listenToSaves();

    assertThrows(NumberFormatException.class,
                 () -> webNotificationStorage.saveAll(List.of(first, failing, makeWebNotificationInfo("page-demo"))));

    assertTrue(announcements.isEmpty());
    assertEquals(givenId, first.getId());
    assertTrue(webNotificationStorage.get(new WebNotificationFilter("page-john"), 0, 10).isEmpty());

    webNotificationStorage.saveAll(List.of(first));
    assertEquals(1, webNotificationStorage.get(new WebNotificationFilter("page-john"), 0, 10).size());
  }

  public void testSaveWritesTheParametersOfANewNotificationWithOneStatement() {
    Statistics statistics = hibernateStatistics();
    try {
      statistics.clear();
      webNotificationStorage.save(makeWebNotificationInfo("rows-john"));
      // The ids of the notification and of the user row, their two inserts, and
      // one insert for the parameters
      assertEquals(5, statistics.getPrepareStatementCount());

      statistics.clear();
      webNotificationStorage.save(makeWebNotificationInfo("rows-mary").setOwnerParameter(fifteenParameters()));
      assertEquals(5, statistics.getPrepareStatementCount());

      statistics.clear();
      webNotificationStorage.save(makeWebNotificationInfo("rows-mary").setOwnerParameter(new HashMap<>()));
      assertEquals(4, statistics.getPrepareStatementCount());

      statistics.clear();
      webNotificationStorage.saveAll(Stream.of("rows-john", "rows-mary", "rows-demo")
                                           .map(user -> makeWebNotificationInfo(user).setOwnerParameter(fifteenParameters()))
                                           .toList());
      assertEquals(15, statistics.getPrepareStatementCount());
    } finally {
      statistics.setStatisticsEnabled(false);
    }
  }

  public void testSaveStoresEveryParameterWithAnIdOfTheSequence() {
    Map<String, String> parameters = fifteenParameters();
    NotificationInfo notification = makeWebNotificationInfo("rows-john").setOwnerParameter(parameters);
    // Parameters refer to the notification row, so its ids are set apart from
    // the ids of the user rows
    long userRowId = nextValue("SEQ_NTF_WEB_USERS");
    long notificationRowId = nextValue("SEQ_NTF_WEB_NOTIFS");
    while (notificationRowId <= userRowId + 10) {
      notificationRowId = nextValue("SEQ_NTF_WEB_NOTIFS");
    }

    long before = nextValue("SEQ_NTF_WEB_PARAMS");
    webNotificationStorage.save(notification);
    long after = nextValue("SEQ_NTF_WEB_PARAMS");

    List<Object[]> rows = parameterRows(notification.getId());
    assertEquals(new ArrayList<>(parameters.keySet()), rows.stream().map(row -> (String) row[1]).toList());
    assertEquals(new ArrayList<>(parameters.values()), rows.stream().map(row -> (String) row[2]).toList());
    // One value of the sequence for each row, in the order of the parameters
    assertEquals(LongStream.range(before + 1, after).boxed().toList(), rows.stream().map(row -> (Long) row[0]).toList());
  }

  public void testSaveInsertsTheNotificationBeforeItsParametersWhateverTheFlushMode() {
    Map<String, String> parameters = fifteenParameters();
    NotificationInfo notification = makeWebNotificationInfo("flush-john").setOwnerParameter(parameters);

    EntityManager entityManager = EntityManagerHolder.get();
    // No automatic flush before a statement: the parameters would be written
    // before the row they refer to
    entityManager.setFlushMode(FlushModeType.COMMIT);
    try {
      webNotificationStorage.save(notification);
    } finally {
      entityManager.setFlushMode(FlushModeType.AUTO);
    }

    assertEquals(parameters.size(), parameterRows(notification.getId()).size());
  }

  public void testNewNotificationIsReadFromTheRowsOfItsParameters() {
    Map<String, String> parameters = fifteenParameters();
    NotificationInfo notification = makeWebNotificationInfo("rows-john").setOwnerParameter(new LinkedHashMap<>(parameters));
    webNotificationStorage.save(notification);
    List<Object[]> savedRows = parameterRows(notification.getId());

    // The persistence context is kept, as for a request that reads what it has
    // just saved
    Map<String, String> read = webNotificationStorage.get(notification.getId()).getOwnerParameter();
    parameters.forEach((name, value) -> assertEquals(name, Objects.toString(value, ""), read.get(name)));
    assertEquals(notification.getId(),
                 webNotificationStorage.getUnreadNotification(PluginTest.ID, "TheActivityId", "rows-john").getId());

    // An update changes the rows instead of adding them again, and the row it
    // adds takes an id of its own
    NotificationInfo update = makeWebNotificationInfo("rows-john").setOwnerParameter(new LinkedHashMap<>(parameters));
    update.setId(notification.getId());
    update.with("quotes", "changed").with("added", "new");
    webNotificationStorage.update(update, false);

    List<Object[]> rows = parameterRows(notification.getId());
    assertEquals(savedRows.size() + 1, rows.size());
    assertEquals("added", rows.get(rows.size() - 1)[1]);
    assertEquals("changed", webNotificationStorage.get(notification.getId()).getOwnerParameter().get("quotes"));
  }

  public void testSaveWritesNothingWhenAParameterIsRefused() {
    List<Long> before = rowCounts();
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put("activityId", "TheActivityId");
    refused.put(null, "a parameter has a name");

    assertThrows(PersistenceException.class,
                 () -> webNotificationStorage.save(makeWebNotificationInfo("rows-john").setOwnerParameter(refused)));
    assertEquals(before, rowCounts());

    assertThrows(PersistenceException.class,
                 () -> webNotificationStorage.saveAll(List.of(makeWebNotificationInfo("rows-mary"),
                                                              makeWebNotificationInfo("rows-demo")
                                                                                                  .setOwnerParameter(refused))));
    assertEquals(before, rowCounts());
  }

  public void testANotificationOfARefusedPageIsSavedByTheNextPage() {
    Map<String, String> parameters = fifteenParameters();
    NotificationInfo notification = makeWebNotificationInfo("again-john").setOwnerParameter(parameters);
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put(null, "value");
    List<NotificationInfo> page = List.of(notification, makeWebNotificationInfo("again-mary").setOwnerParameter(refused));
    List<Long> before = rowCounts();
    assertThrows(PersistenceException.class, () -> webNotificationStorage.saveAll(page));
    assertEquals(before, rowCounts());

    webNotificationStorage.saveAll(List.of(notification));

    assertEquals(List.of(before.get(0) + 1, before.get(1) + 1, before.get(2) + parameters.size()), rowCounts());
    List<Object[]> rows = parameterRows(notification.getId());
    assertEquals(new ArrayList<>(parameters.keySet()), rows.stream().map(row -> (String) row[1]).toList());
    assertEquals(new ArrayList<>(parameters.values()), rows.stream().map(row -> (String) row[2]).toList());
  }

  public void testSaveWritesNothingWhenItsParametersCantBeRead() {
    List<Long> before = rowCounts();
    // A failure that the database doesn't see, so that nothing but the storage
    // marks the transaction
    Map<String, String> unreadable = new LinkedHashMap<>() {
      @Override
      public Set<Map.Entry<String, String>> entrySet() {
        throw new IllegalStateException("The parameters can't be read");
      }
    };
    unreadable.put("activityId", "TheActivityId");

    assertThrows(IllegalStateException.class,
                 () -> webNotificationStorage.save(makeWebNotificationInfo("rows-john").setOwnerParameter(unreadable)));
    assertEquals(before, rowCounts());
  }

  /** Fifteen parameters, with each kind of value a notification holds */
  private Map<String, String> fifteenParameters() {
    Map<String, String> parameters = new LinkedHashMap<>();
    parameters.put("activityId", "TheActivityId");
    parameters.put("quotes", "it's a \"quoted\" value");
    parameters.put("symbols", "a\\b %_ ? :name ;--");
    parameters.put("fourBytes", "smile \uD83D\uDE00 and \u6F22\u5B57");
    parameters.put("empty", "");
    parameters.put("nothing", null);
    // The ids of those who liked grow without limit
    parameters.put("longValue", "x".repeat(200000));
    for (int i = parameters.size(); i < 15; i++) {
      parameters.put("param" + i, "value" + i);
    }
    return parameters;
  }

  private long nextValue(String sequence) {
    return ((Number) EntityManagerHolder.get()
                                        .createNativeQuery("CALL NEXT VALUE FOR " + sequence)
                                        .getSingleResult()).longValue();
  }

  /** The id, name and value of each parameter row, in the order of the ids */
  private List<Object[]> parameterRows(String notificationId) {
    return EntityManagerHolder.get()
                              .createQuery("SELECT p.id, p.name, p.value"
                                  + " FROM NotificationsWebParamsEntity p, NotificationsWebUsersEntity u"
                                  + " WHERE u.id = :id AND p.webNotification = u.webNotification ORDER BY p.id",
                                           Object[].class)
                              .setParameter("id", Long.parseLong(notificationId))
                              .getResultList();
  }

  /** The rows of notifications, of users and of parameters */
  private List<Long> rowCounts() {
    return Stream.of("NotificationsWebNotifEntity", "NotificationsWebUsersEntity", "NotificationsWebParamsEntity")
                 .map(entity -> EntityManagerHolder.get()
                                                   .createQuery("SELECT COUNT(e) FROM " + entity + " e", Long.class)
                                                   .getSingleResult())
                 .toList();
  }

  /**
   * Collects the events of the saved notifications, each with whether a
   * transaction was active when it was raised
   */
  private List<String> listenToSaves() {
    if (!saveListenerRegistered) {
      Listener<String, Object> listener = new Listener<String, Object>() {
        @Override
        public void onEvent(Event<String, Object> event) throws Exception {
          SAVE_ANNOUNCEMENTS.add(event.getEventName() + " " + event.getSource() + " " + event.getData() + " "
              + EntityManagerHolder.get().getTransaction().isActive());
        }
      };
      ListenerService listenerService = getService(ListenerService.class);
      listenerService.addListener(NOTIFICATION_WEB_SAVED_EVENT, listener);
      listenerService.addListener(NOTIFICATION_WEB_CREATED_EVENT, listener);
      listenerService.addListener(NOTIFICATION_WEB_BADGE_UPDATED_EVENT, listener);
      saveListenerRegistered = true;
    }
    SAVE_ANNOUNCEMENTS.clear();
    return SAVE_ANNOUNCEMENTS;
  }

  private void saveNotifications(String userId, int number) {
    for (int i = 0; i < number; i++) {
      webNotificationStorage.save(makeWebNotificationInfo(userId));
    }
  }

  /** The number of SQL statements prepared while the action runs */
  private long statementsOf(Runnable action) {
    Statistics statistics = hibernateStatistics();
    statistics.clear();
    try {
      action.run();
      return statistics.getPrepareStatementCount();
    } finally {
      statistics.setStatisticsEnabled(false);
    }
  }

  private JPAWebNotificationStorage storageOn(WebUsersDAO dao) {
    return new JPAWebNotificationStorage(webNotifDAO,
                                         webParamsDAO,
                                         dao,
                                         getService(UserSettingService.class),
                                         getService(ListenerService.class));
  }

  private List<String> idsOf(String userId) {
    return webNotificationStorage.get(new WebNotificationFilter(userId), 0, 100)
                                 .stream()
                                 .map(NotificationInfo::getId)
                                 .toList();
  }

  /** Adds the read events to the events {@link #listenToSaves()} collects */
  private List<String> listenToReads() {
    if (!readListenerRegistered) {
      getService(ListenerService.class).addListener(NOTIFICATION_WEB_READ_EVENT, new Listener<String, Object>() {
        @Override
        public void onEvent(Event<String, Object> event) throws Exception {
          SAVE_ANNOUNCEMENTS.add(event.getEventName() + " " + event.getSource() + " "
              + EntityManagerHolder.get().getTransaction().isActive());
        }
      });
      readListenerRegistered = true;
    }
    return listenToSaves();
  }

  private void updateNatively(String sql, Object parameter) {
    EntityManager entityManager = EntityManagerHolder.get();
    entityManager.getTransaction().begin();
    entityManager.createNativeQuery(sql).setParameter(1, parameter).executeUpdate();
    entityManager.getTransaction().commit();
    entityManager.clear();
  }

  private int countNatively(String sql, Object parameter) {
    return ((Number) EntityManagerHolder.get()
                                        .createNativeQuery(sql)
                                        .setParameter(1, parameter)
                                        .getSingleResult()).intValue();
  }

  private Statistics hibernateStatistics() {
    Statistics statistics = getService(EntityManagerService.class).getEntityManagerFactory()
                                                                  .unwrap(SessionFactory.class)
                                                                  .getStatistics();
    statistics.setStatisticsEnabled(true);
    return statistics;
  }

  private String describe(NotificationInfo notification) {
    return String.join("|",
                       notification.getTo(),
                       notification.getTitle(),
                       notification.getFrom(),
                       notification.getKey().getId(),
                       new TreeMap<>(notification.getOwnerParameter()).toString(),
                       String.valueOf(notification.isRead()),
                       String.valueOf(notification.isOnPopOver()),
                       String.valueOf(notification.isResetOnBadge()));
  }

  /**
   * The badge number counts rows whose reset flag is false, and markRead sets
   * it — so it changes the number exactly as hidePopover does and must tell
   * whoever displays that number elsewhere.
   */
  public void testMarkReadBroadcastsBadgeUpdate() throws Exception {
    String userId = "root";
    userIds.add(userId);
    List<String> notifiedUsers = listenToBadgeUpdates();
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    NotificationInfo notif = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10).get(0);
    notifiedUsers.clear();

    webNotificationStorage.markRead(notif.getId());

    assertTrue("markRead must announce the badge change", notifiedUsers.contains(userId));
  }

  /**
   * This is the overload the lifetime-cleanup job calls. Deleting rows that
   * were still counted changes their owners' badge, so every distinct receiver
   * of the run has to be told — once, not once per notification.
   */
  public void testRemoveByLifetimeBroadcastsOncePerReceiver() throws Exception {
    String firstUser = "root";
    String secondUser = "demo";
    userIds.add(firstUser);
    userIds.add(secondUser);
    webNotificationStorage.save(makeWebNotificationInfoUpdatedBeforeNow(firstUser));
    webNotificationStorage.save(makeWebNotificationInfoUpdatedBeforeNow(firstUser));
    webNotificationStorage.save(makeWebNotificationInfoUpdatedBeforeNow(secondUser));
    restartTransaction();
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.remove(0);

    assertEquals("each receiver must be told exactly once per run",
                 1,
                 notifiedUsers.stream().filter(firstUser::equals).count());
    assertEquals(1, notifiedUsers.stream().filter(secondUser::equals).count());
  }

  /**
   * The per-user overload already batched its broadcast; this pins that it
   * still fires, and only for the user whose notifications were removed.
   */
  public void testRemoveForUserBroadcastsOnce() throws Exception {
    String userId = "root";
    String otherUserId = "demo";
    userIds.add(userId);
    userIds.add(otherUserId);
    webNotificationStorage.save(makeWebNotificationInfoUpdatedBeforeNow(userId));
    webNotificationStorage.save(makeWebNotificationInfoUpdatedBeforeNow(userId));
    webNotificationStorage.save(makeWebNotificationInfoUpdatedBeforeNow(otherUserId));
    restartTransaction();
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.remove(userId, 0);

    assertEquals(1, notifiedUsers.stream().filter(userId::equals).count());
    assertFalse(notifiedUsers.contains(otherUserId));
  }

  /**
   * A new notification arriving is the main case: it raises the counter, and
   * WebLifecycle reaches this storage directly without going through the
   * service, which is why the event lives here rather than a layer up.
   */
  public void testSaveBroadcastsBadgeUpdateOnce() throws Exception {
    String userId = "root";
    userIds.add(userId);
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.save(makeWebNotificationInfo(userId));

    assertEquals(1, notifiedUsers.stream().filter(userId::equals).count());
  }

  /** Marking everything read zeroes the counter, so it has to be announced. */
  public void testMarkAllReadBroadcastsBadgeUpdate() throws Exception {
    String userId = "demo";
    userIds.add(userId);
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    ConversationState.setCurrent(new ConversationState(new Identity(userId)));
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.markAllRead(userId);

    assertTrue("markAllRead must announce the badge change", notifiedUsers.contains(userId));
  }

  /**
   * hidePopover performs the same reset as markRead, and was the one path that
   * already announced it — pinned so the pair cannot drift apart again.
   */
  public void testHidePopoverBroadcastsBadgeUpdate() throws Exception {
    String userId = "root";
    userIds.add(userId);
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    NotificationInfo notif = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10).get(0);
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.hidePopover(notif.getId());

    assertTrue("hidePopover must announce the badge change", notifiedUsers.contains(userId));
  }

  /** Removing a single notification changes the count of its owner only. */
  public void testRemoveByIdBroadcastsBadgeUpdate() throws Exception {
    String userId = "root";
    userIds.add(userId);
    webNotificationStorage.save(makeWebNotificationInfo(userId));
    NotificationInfo notif = webNotificationStorage.get(new WebNotificationFilter(userId), 0, 10).get(0);
    List<String> notifiedUsers = listenToBadgeUpdates();

    webNotificationStorage.remove(notif.getId());

    assertEquals(1, notifiedUsers.stream().filter(userId::equals).count());
  }

  /**
   * More old rows than two groups: all go with their notifications and
   * parameters, the recent one stays, each deleted row is announced once, and
   * each badge once for the whole run, but for a user whose deleted rows were
   * not counted in it. A second run finds nothing left and returns false.
   */
  public void testRemoveByLifetimeDeletesAllOldRowsInGroups() throws Exception {
    deleteAllWebNotifications();
    String countedUser = "root";
    String resetUser = "demo";
    userIds.add(countedUser);
    userIds.add(resetUser);
    List<NotificationInfo> oldNotifications = new ArrayList<>(saveOldNotifications(countedUser, 1050));
    oldNotifications.addAll(saveOldNotifications(resetUser, 10));
    webNotificationStorage.resetNumberOnBadge(resetUser);
    NotificationInfo recent = makeWebNotificationInfo(countedUser);
    webNotificationStorage.save(recent);
    restartTransaction();
    Set<String> oldNotificationIds = oldNotifications.stream()
                                                     .map(info -> String.valueOf(notificationId(info)))
                                                     .collect(Collectors.toSet());
    List<String> badgeUsers = listenToBadgeUpdates();
    List<String> deletedIds = listenToDeletions();

    assertTrue(webNotificationStorage.remove(30));

    assertEquals(1, webUsersDAO.count().intValue());
    assertEquals(1, webNotifDAO.count().intValue());
    assertEquals(2, webParamsDAO.count().intValue());
    assertEquals("TheActivityId", webNotificationStorage.get(recent.getId()).getValueOwnerParameter("activityId"));
    assertEquals(oldNotifications.size(), deletedIds.size());
    assertEquals(oldNotificationIds, new HashSet<>(deletedIds));
    assertEquals(Collections.singletonList(countedUser), badgeUsers);

    assertFalse(webNotificationStorage.remove(30));
  }

  /**
   * A notification that a more recent row still names is kept with its
   * parameters: only the old row naming it is deleted.
   */
  public void testRemoveByLifetimeKeepsANotificationNamedByARecentRow() throws Exception {
    deleteAllWebNotifications();
    String userId = "root";
    String otherUserId = "demo";
    userIds.add(userId);
    userIds.add(otherUserId);
    NotificationInfo shared = makeWebNotificationInfoUpdatedBeforeNow(userId);
    webNotificationStorage.save(shared);
    NotificationInfo alone = makeWebNotificationInfoUpdatedBeforeNow(userId);
    webNotificationStorage.save(alone);
    WebNotifEntity sharedNotification = webUsersDAO.find(Long.parseLong(shared.getId())).getNotification();
    long sharedNotificationId = sharedNotification.getId();
    long aloneNotificationId = notificationId(alone);
    WebUsersEntity recentRow = new WebUsersEntity().setReceiver(otherUserId).setUpdateDate(Calendar.getInstance());
    recentRow.setNotification(sharedNotification);
    long recentRowId = webUsersDAO.create(recentRow).getId();
    restartTransaction();

    assertTrue(webNotificationStorage.remove(30));

    assertNull(webUsersDAO.find(Long.parseLong(shared.getId())));
    assertNotNull(webUsersDAO.find(recentRowId));
    assertEquals(2, webNotifDAO.find(sharedNotificationId).getParameters().size());
    assertNull(webUsersDAO.find(Long.parseLong(alone.getId())));
    assertNull(webNotifDAO.find(aloneNotificationId));
    assertEquals(2, webParamsDAO.count().intValue());
  }

  /** A group costs the same statements whatever the number of its rows. */
  public void testRemoveByLifetimeRunsTheSameStatementsWhateverTheRows() throws Exception {
    deleteAllWebNotifications();
    userIds.add("root");

    long statementsForFewRows = countStatementsToRemove(3);
    long statementsForManyRows = countStatementsToRemove(60);

    assertTrue(statementsForFewRows > 0);
    assertEquals(statementsForFewRows, statementsForManyRows);
  }

  /**
   * What was read before the cleanup, in the same request, is not served again
   * from the persistence context after it.
   */
  public void testRemoveByLifetimeLeavesNoDeletedEntityInThePersistenceContext() throws Exception {
    deleteAllWebNotifications();
    String userId = "root";
    userIds.add(userId);
    NotificationInfo info = makeWebNotificationInfoUpdatedBeforeNow(userId);
    webNotificationStorage.save(info);
    WebUsersEntity row = webUsersDAO.find(Long.parseLong(info.getId()));
    long notificationId = row.getNotification().getId();
    long parameterId = row.getNotification().getParameters().iterator().next().getId();

    webNotificationStorage.remove(30);

    assertNull(webNotificationStorage.get(info.getId()));
    assertNull(webNotifDAO.find(notificationId));
    assertNull(webParamsDAO.find(parameterId));
  }

  /**
   * A group that fails is rolled back and ends the run: the groups before it
   * stay deleted and announced, the ones after it are left for the next run.
   */
  public void testRemoveByLifetimeStopsAtAFailedGroup() throws Exception {
    deleteAllWebNotifications();
    userIds.add("root");
    userIds.add("demo");
    // A first group, then a second one and one row of a third one
    saveOldNotifications("root", 500);
    saveOldNotifications("demo", 501);
    WebParamsDAO failingParamsDAO = spy(webParamsDAO);
    doCallRealMethod().doThrow(new IllegalStateException("Expected failure"))
                      .doCallRealMethod()
                      .when(failingParamsDAO)
                      .deleteByNotificationIds(anyList());
    JPAWebNotificationStorage failingStorage = new JPAWebNotificationStorage(webNotifDAO,
                                                                             failingParamsDAO,
                                                                             webUsersDAO,
                                                                             getService(UserSettingService.class),
                                                                             getService(ListenerService.class));
    List<String> badgeUsers = listenToBadgeUpdates();
    List<String> deletedIds = listenToDeletions();

    assertTrue(failingStorage.remove(30));

    assertEquals(501, webUsersDAO.count().intValue());
    assertEquals(501, webNotifDAO.count().intValue());
    assertEquals(1002, webParamsDAO.count().intValue());
    assertEquals(500, deletedIds.size());
    assertEquals(Collections.singletonList("root"), badgeUsers);
  }

  /**
   * A row moved to the top, its notification updated, after its group was read
   * stays, with its notification and parameters.
   */
  public void testRemoveByLifetimeKeepsARowRefreshedSinceItWasRead() throws Exception {
    deleteAllWebNotifications();
    userIds.add("root");
    List<NotificationInfo> notifications = saveOldNotifications("root", 2);
    NotificationInfo refreshed = notifications.get(0);
    long refreshedId = notificationId(refreshed);
    int paramsPerNotification = webParamsDAO.count().intValue() / 2;
    WebUsersDAO refreshingUsersDAO = spy(webUsersDAO);
    doAnswer(invocation -> {
      Object rows = invocation.callRealMethod();
      webNotificationStorage.update(refreshed, true);
      return rows;
    }).when(refreshingUsersDAO).findWebNotifsToPurge(any(Calendar.class), anyLong(), anyInt());

    assertTrue(storageWith(refreshingUsersDAO).remove(30));

    assertEquals(1, webUsersDAO.count().intValue());
    assertNotNull(webUsersDAO.find(Long.parseLong(refreshed.getId())));
    assertEquals(1, webNotifDAO.count().intValue());
    assertNotNull(webNotifDAO.find(refreshedId));
    assertTrue(paramsPerNotification > 0);
    assertEquals(paramsPerNotification, webParamsDAO.count().intValue());
  }

  /**
   * A group whose delete removes nothing, as when another server has removed it,
   * announces nothing, and the cleanup goes on after it instead of reading it
   * again.
   */
  public void testRemoveByLifetimeReadsEachRowOnceWhenNothingIsDeleted() throws Exception {
    deleteAllWebNotifications();
    userIds.add("root");
    saveOldNotifications("root", 501);
    WebUsersDAO usersDAO = spy(webUsersDAO);
    doReturn(0).when(usersDAO).deleteByIds(anyList(), any(Calendar.class));
    List<Integer> groupSizes = new ArrayList<>();
    doAnswer(invocation -> {
      if (groupSizes.size() > 2) {
        throw new IllegalStateException("The same rows are read again and again");
      }
      List<?> rows = (List<?>) invocation.callRealMethod();
      groupSizes.add(rows.size());
      return rows;
    }).when(usersDAO).findWebNotifsToPurge(any(Calendar.class), anyLong(), anyInt());
    List<String> badgeUsers = listenToBadgeUpdates();
    List<String> deletedIds = listenToDeletions();

    assertFalse(storageWith(usersDAO).remove(30));

    assertEquals(Arrays.asList(500, 1), groupSizes);
    assertEquals(501, webUsersDAO.count().intValue());
    assertEquals(501, webNotifDAO.count().intValue());
    assertTrue(deletedIds.isEmpty());
    assertTrue(badgeUsers.isEmpty());
  }

  /**
   * The cleanup starts its own request lifecycle when its caller has none, with
   * no transaction around its groups: each group commits on its own, so that a
   * failed commit stops the run.
   */
  public void testRemoveByLifetimeReadsInItsOwnLifecycleWithoutATransaction() throws Exception {
    deleteAllWebNotifications();
    userIds.add("root");
    saveOldNotifications("root", 1);
    EntityManagerService entityManagerService = getService(EntityManagerService.class);
    List<String> readStates = new ArrayList<>();
    WebUsersDAO usersDAO = spy(webUsersDAO);
    doAnswer(invocation -> {
      EntityManager entityManager = entityManagerService.getEntityManager();
      if (entityManager == null) {
        readStates.add("no entity manager");
      } else {
        readStates.add(entityManager.getTransaction().isActive() ? "in a transaction" : "no transaction");
      }
      return invocation.callRealMethod();
    }).when(usersDAO).findWebNotifsToPurge(any(Calendar.class), anyLong(), anyInt());
    JPAWebNotificationStorage storage = storageWith(usersDAO);

    // Ends every request lifecycle the test has started
    int lifecycles = 0;
    while (entityManagerService.getEntityManager() != null && lifecycles < 10) {
      end();
      lifecycles++;
    }
    boolean removed;
    try {
      assertNull(entityManagerService.getEntityManager());
      removed = storage.remove(30);
    } finally {
      for (int i = 0; i < lifecycles; i++) {
        begin();
      }
    }

    assertTrue(removed);
    assertEquals(Collections.singletonList("no transaction"), readStates);
  }

  private JPAWebNotificationStorage storageWith(WebUsersDAO usersDAO) {
    return new JPAWebNotificationStorage(webNotifDAO,
                                         webParamsDAO,
                                         usersDAO,
                                         getService(UserSettingService.class),
                                         getService(ListenerService.class));
  }

  /**
   * A notification last updated a minute ago. A removal by lifetime deletes
   * what was updated strictly before its cutoff, now minus the lifetime: with a
   * lifetime of 0, a notification saved in the same millisecond as the cutoff
   * is kept.
   */
  private NotificationInfo makeWebNotificationInfoUpdatedBeforeNow(String userId) {
    return makeWebNotificationInfo(userId).setLastModifiedDate(System.currentTimeMillis() - 60000);
  }

  /**
   * Collects the usernames announced on the badge event, so a test can assert
   * who was told and how many times.
   * <p>
   * ListenerService exposes no removal, and the container is shared across
   * tests, so the listener is registered exactly once for the whole class and
   * the collected usernames are reset per test rather than piling up a new
   * listener on every call.
   */
  private List<String> listenToBadgeUpdates() {
    if (!badgeListenerRegistered) {
      getService(ListenerService.class).addListener(NOTIFICATION_WEB_BADGE_UPDATED_EVENT,
                                                    new Listener<String, Object>() {
                                                      @Override
                                                      public void onEvent(Event<String, Object> event) throws Exception {
                                                        BADGE_NOTIFIED_USERS.add(event.getSource());
                                                      }
                                                    });
      badgeListenerRegistered = true;
    }
    BADGE_NOTIFIED_USERS.clear();
    return BADGE_NOTIFIED_USERS;
  }

  private void deleteAllWebNotifications() {
    webParamsDAO.deleteAll();
    webUsersDAO.deleteAll();
    restartTransaction();
    webNotifDAO.deleteAll();
    restartTransaction();
  }

  private List<NotificationInfo> saveOldNotifications(String userId, int count) {
    List<NotificationInfo> notifications = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      NotificationInfo info = makeWebNotificationInfoUpdatedBeforeNow(userId);
      webNotificationStorage.save(info);
      notifications.add(info);
      if (i % 100 == 99) {
        restartTransaction();
      }
    }
    restartTransaction();
    return notifications;
  }

  private long notificationId(NotificationInfo info) {
    return webUsersDAO.find(Long.parseLong(info.getId())).getNotification().getId();
  }

  private long countStatementsToRemove(int rows) {
    saveOldNotifications("root", rows);
    Statistics statistics = getService(EntityManagerService.class).getEntityManagerFactory()
                                                                  .unwrap(SessionFactory.class)
                                                                  .getStatistics();
    statistics.setStatisticsEnabled(true);
    statistics.clear();
    webNotificationStorage.remove(30);
    long statements = statistics.getPrepareStatementCount();
    statistics.setStatisticsEnabled(false);
    assertEquals(0, webUsersDAO.count().intValue());
    return statements;
  }

  /** Collects the notification ids announced on the deletion event. */
  private List<String> listenToDeletions() {
    if (!deletedListenerRegistered) {
      getService(ListenerService.class).addListener(NOTIFICATION_WEB_DELETED_EVENT,
                                                    new Listener<String, Object>() {
                                                      @Override
                                                      public void onEvent(Event<String, Object> event) throws Exception {
                                                        DELETED_NOTIFICATION_IDS.add(event.getSource());
                                                      }
                                                    });
      deletedListenerRegistered = true;
    }
    DELETED_NOTIFICATION_IDS.clear();
    return DELETED_NOTIFICATION_IDS;
  }
}
