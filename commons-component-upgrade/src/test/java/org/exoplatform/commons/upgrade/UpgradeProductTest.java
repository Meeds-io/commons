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
package org.exoplatform.commons.upgrade;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.LoggerFactory;
import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.info.MissingProductInformationException;
import org.exoplatform.commons.info.ProductInformations;
import org.exoplatform.commons.testing.BaseCommonsTestCase;
import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.component.test.ConfigurationUnit;
import org.exoplatform.component.test.ConfiguredBy;
import org.exoplatform.component.test.ContainerScope;
import org.exoplatform.container.configuration.ConfigurationManager;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.container.xml.ValueParam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

@ConfiguredBy({
  @ConfigurationUnit(scope = ContainerScope.PORTAL, path = "conf/exo.commons.component.upgrade-local-configuration.xml"),
})
public class UpgradeProductTest extends BaseCommonsTestCase {
  private static final String      OLD_PRODUCT_INFORMATIONS_FILE   = "classpath:/conf/data/product_old.properties";

  private static final String      NEW_PRODUCT_INFORMATIONS_FILE   = "classpath:/conf/data/product_new.properties";

  private static final String      NEWER_PRODUCT_INFORMATIONS_FILE = "classpath:/conf/data/product_newer.properties";

  private ProductInformations      productInformations;

  private SettingService           settingService;

  private UpgradeProductService    upgradeService;

  protected ConfigurationManager   configurationManager;

  private static ArrayList<String> versions;

  public UpgradeProductTest() {
    setForceContainerReload(true);
  }

  @Override
  public void setUp() throws Exception {
    super.setUp();
    this.upgradeService = getContainer().getComponentInstanceOfType(UpgradeProductService.class);
    this.productInformations = getService(ProductInformations.class);
    this.settingService = getService(SettingService.class);
    this.configurationManager = getService(ConfigurationManager.class);
    versions = new ArrayList<String>();
  }

  public void testProcessUpgrade() throws MissingProductInformationException {
    PropertyManager.setProperty("commons.upgrade.portalPlugin.enable", "true");
    PropertyManager.setProperty("commons.upgrade.dummyPlugin.enable", "false");

    InitParams params;
    ValueParam param;

    // Create upgrade plugin for portal
    params = new InitParams();
    param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.portal");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("1");
    params.addParameter(param);

    UpgradePluginFromVersionZERO upgradePortalPlugin = new UpgradePluginFromVersionZERO(params);
    upgradePortalPlugin.setName("portalUpgrade");

    // Create upgrade plugin for Social
    params = new InitParams();
    param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    UpgradePluginFromVersionX upgradeSocialPlugin = new UpgradePluginFromVersionX(params);
    upgradeSocialPlugin.setName("socialUpgrade");

    // Creare a dummy plugin: is not enabled
    UpgradeProductPlugin dummyPlugin = new UpgradeProductPlugin(params) {

      @Override
      public boolean shouldProceedToUpgrade(String previousVersion, String newVersion) {
        return true;
      }

      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        // Do Nothing
      }
    };
    dummyPlugin.setName("dummyPlugin");

    // Property enable = true
    assertTrue(upgradePortalPlugin.isEnabled());
    // Property enable = null
    assertTrue(upgradeSocialPlugin.isEnabled());
    // Set property enable = false
    assertFalse(dummyPlugin.isEnabled());

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    String portalVersion = productInformations.getVersion("org.gatein.portal");
    String portalPrevVersion = productInformations.getPreviousVersion("org.gatein.portal");
    String socialVersion = productInformations.getVersion("org.exoplatform.social");
    String socialPrevVersion = productInformations.getPreviousVersion("org.exoplatform.social");

    // Verify upgrade portal plugin: only upgrade from version 0
    assertEquals(portalPrevVersion.equals("0"), versions.contains(portalVersion + "-ZERO-Version"));

    // Verify upgrade Social plugin: only upgrade from version != 0
    assertEquals(socialPrevVersion.equals("0"), versions.contains(socialVersion + "-X-Version"));
  }

  public void testProcessDevelopmentVersionUpgrade() throws Exception {
    PropertyManager.setProperty("commons.upgrade.developmentUpgrade.enable", "true");
    upgradeService.start();
    restartTransaction();

    // Create upgrade plugin for portal
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.meeds");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("1");
    params.addParameter(param);

    UpgradePluginExecutedOnce developmentUpgradePlugin = new UpgradePluginExecutedOnce(params);
    developmentUpgradePlugin.setName("developmentUpgrade");
    upgradeService.addUpgradePlugin(developmentUpgradePlugin);

    // Property enable = true
    assertTrue(developmentUpgradePlugin.isEnabled());

    UpgradePluginExecutedOnce.PROCESSED = false;
    upgradeService.start();
    assertTrue(UpgradePluginExecutedOnce.PROCESSED);
    restartTransaction();

    resetPreviousProductInformation(NEW_PRODUCT_INFORMATIONS_FILE);
    UpgradePluginExecutedOnce.PROCESSED = false;
    upgradeService.start();
    assertFalse(UpgradePluginExecutedOnce.PROCESSED);

    updateNewProductionInformations(NEWER_PRODUCT_INFORMATIONS_FILE);

    upgradeService.start();
    assertTrue(UpgradePluginExecutedOnce.PROCESSED);
  }

  public void testUpgradeWithDisabledPlugin() {
    InitParams params;
    ValueParam param;

    // Create upgrade plugin for portal
    params = new InitParams();
    param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.portal");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("1");
    params.addParameter(param);

    UpgradePluginFromVersionX upgradePortalPlugin = new UpgradePluginFromVersionX(params);
    upgradePortalPlugin.setName("portalUpgrade");

    params = new InitParams();
    param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    // Creare a dummy plugin: is not enabled
    UpgradeProductPlugin dummyPlugin = new UpgradeProductPlugin(params) {

      @Override
      public boolean shouldProceedToUpgrade(String previousVersion, String newVersion) {
        return true;
      }

      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        // Do Nothing
      }
    };
    dummyPlugin.setName("dummyPlugin");

    upgradeService.addUpgradePlugin(upgradePortalPlugin);
    upgradeService.addUpgradePlugin(dummyPlugin);
    productInformations.start();
    upgradeService.start();

    assertFalse(dummyPlugin.isEnabled());
    assertTrue(upgradePortalPlugin.isEnabled());
  }

  public void testUpgradeWithTargetVersion() {
    productInformations.setFirstRun(false);

    // Create upgrade plugin for Social
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_TARGET_PARAMETER);
    param.setValue("1.0-M3");
    params.addParameter(param);

    UpgradePluginWithTargetVersion upgradeProductPlugin = new UpgradePluginWithTargetVersion(params);
    upgradeProductPlugin.setName("UpgradePluginWithTargetVersion");

    assertEquals("1.0-M3", upgradeProductPlugin.getTargetVersion());

    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    try {
      resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);
    } catch (Exception e) {
      fail(e);
    }

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertEquals(1, UpgradePluginWithTargetVersion.COUNT.get());
    assertTrue(UpgradePluginWithTargetVersion.PROCESSED);

    UpgradePluginWithTargetVersion.PROCESSED = false;

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertFalse(UpgradePluginWithTargetVersion.PROCESSED);
  }

  public void testUpgradeAsynchronous() {
    productInformations.setFirstRun(false);

    // Create upgrade plugin for Social
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    UpgradePluginAsynchronous upgradeProductPlugin = new UpgradePluginAsynchronous(params);

    assertFalse(upgradeProductPlugin.isAsyncUpgradeExecution());

    param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_ASYNC);
    param.setValue("true");
    params.addParameter(param);
    upgradeProductPlugin = new UpgradePluginAsynchronous(params);

    assertTrue(upgradeProductPlugin.isAsyncUpgradeExecution());

    upgradeProductPlugin.setName("UpgradePluginAsynchronous");
    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    try {
      resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);
    } catch (Exception e) {
      fail(e);
    }

    // Lock current thread twice to wait until Upgrade plugin has finished its
    // execution
    upgradeProductPlugin.executeParentThread.lock();

    // Interrupt Upgrade plugin execution
    upgradeProductPlugin.executePluginLock.lock();
    try {
      // invoke productInformations() explicitly to store the new version in DB
      productInformations.start();
      upgradeService.start();

      assertFalse(UpgradePluginAsynchronous.PROCESSED);
    } finally {
      // Proceed Upgrade plugin execution
      upgradeProductPlugin.executePluginLock.unlock();
    }

    // Force wait until the Upgrade Task finishes its execution
    upgradeProductPlugin.executeParentThread.lock();
    upgradeProductPlugin.executeParentThread.unlock();

    assertEquals(1, UpgradePluginAsynchronous.COUNT.get());
    assertTrue(UpgradePluginAsynchronous.PROCESSED);

    // Start test for the second Upgrade Plugin execution

    UpgradePluginAsynchronous.PROCESSED = false;
    updateNewProductionInformations(NEWER_PRODUCT_INFORMATIONS_FILE);

    // Lock current thread twice to wait until Upgrade plugin has finished its
    // execution
    upgradeProductPlugin.executeParentThread.lock();

    // Interrupt Upgrade plugin execution
    upgradeProductPlugin.executePluginLock.lock();

    try {
      // invoke productInformations() explicitly to store the new version in DB
      productInformations.start();
      upgradeService.start();
    } finally {
      // Proceed Upgrade plugin execution
      upgradeProductPlugin.executePluginLock.unlock();
    }

    upgradeProductPlugin.executeParentThread.lock();
    upgradeProductPlugin.executeParentThread.unlock();

    assertEquals(2, UpgradePluginAsynchronous.COUNT.get());
    assertTrue(UpgradePluginAsynchronous.PROCESSED);
  }

  public void testUpgradeExecutedOnce() {
    productInformations.setFirstRun(false);

    // Create upgrade plugin for Social
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    UpgradePluginExecutedOnce upgradeProductPlugin = new UpgradePluginExecutedOnce(params);
    assertFalse(upgradeProductPlugin.isExecuteOnlyOnce());

    param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_EXECUTE_ONCE_PARAMETER);
    param.setValue("true");
    params.addParameter(param);
    upgradeProductPlugin = new UpgradePluginExecutedOnce(params);

    assertTrue(upgradeProductPlugin.isExecuteOnlyOnce());

    upgradeProductPlugin.setName("UpgradePluginExecutedOnce");
    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    try {
      resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);
    } catch (Exception e) {
      fail(e);
    }

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertTrue(UpgradePluginExecutedOnce.PROCESSED);

    UpgradePluginExecutedOnce.PROCESSED = false;

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertFalse(UpgradePluginExecutedOnce.PROCESSED);
  }

  public void testUpgradeErrorFirstCallWithTargetVersion() {
    productInformations.setFirstRun(false);

    // Create upgrade plugin for social
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_EXECUTE_ONCE_PARAMETER);
    param.setValue("true");
    params.addParameter(param);

    param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_TARGET_PARAMETER);
    param.setValue("1.0-M5");
    params.addParameter(param);

    UpgradePluginErrorFirstCall.PROCESSED = false;
    UpgradePluginErrorFirstCall.COUNT = new AtomicLong(0);

    UpgradePluginErrorFirstCall upgradeProductPlugin = new UpgradePluginErrorFirstCall(params);
    upgradeProductPlugin.setName("UpgradePluginErrorFirstCallWithTargetVersion");
    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    try {
      resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);
    } catch (Exception e) {
      fail(e);
    }

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertFalse(UpgradePluginErrorFirstCall.PROCESSED);
    assertEquals(1, UpgradePluginErrorFirstCall.COUNT.get());

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertEquals(2, UpgradePluginErrorFirstCall.COUNT.get());
    assertTrue(UpgradePluginErrorFirstCall.PROCESSED);
  }

  public void testUpgradeErrorFirstCall() {
    productInformations.setFirstRun(false);

    // Create upgrade plugin for Social
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("2");
    params.addParameter(param);

    param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_EXECUTE_ONCE_PARAMETER);
    param.setValue("true");
    params.addParameter(param);

    UpgradePluginErrorFirstCall.PROCESSED = false;
    UpgradePluginErrorFirstCall.COUNT = new AtomicLong(0);

    UpgradePluginErrorFirstCall upgradeProductPlugin = new UpgradePluginErrorFirstCall(params);
    upgradeProductPlugin.setName("UpgradePluginErrorFirstCall");
    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    try {
      resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);
    } catch (Exception e) {
      fail(e);
    }

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertFalse(UpgradePluginErrorFirstCall.PROCESSED);
    assertEquals(1, UpgradePluginErrorFirstCall.COUNT.get());

    // invoke productInformations() explicitly to store the new version in DB
    productInformations.start();
    upgradeService.start();

    assertEquals(2, UpgradePluginErrorFirstCall.COUNT.get());
    assertTrue(UpgradePluginErrorFirstCall.PROCESSED);
  }

  public void testUpgradeFailedAtAnUnchangedVersionIsAttemptedAgain() throws Exception {
    productInformations.setFirstRun(false);
    updateNewProductionInformations(NEW_PRODUCT_INFORMATIONS_FILE);
    resetPreviousProductInformation(NEW_PRODUCT_INFORMATIONS_FILE);

    UpgradePluginErrorFirstCall.PROCESSED = false;
    UpgradePluginErrorFirstCall.COUNT = new AtomicLong(0);
    UpgradePluginErrorFirstCall upgradeProductPlugin = new UpgradePluginErrorFirstCall(socialPluginParams());
    upgradeProductPlugin.setName("UpgradePluginErrorAtUnchangedVersion");
    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    upgradeService.start();
    assertEquals(1, UpgradePluginErrorFirstCall.COUNT.get());
    assertFalse(UpgradePluginErrorFirstCall.PROCESSED);

    upgradeService.start();
    assertEquals(2, UpgradePluginErrorFirstCall.COUNT.get());
    assertTrue(UpgradePluginErrorFirstCall.PROCESSED);

    // Not run again once it succeeded
    upgradeService.start();
    assertEquals(2, UpgradePluginErrorFirstCall.COUNT.get());
  }

  public void testUpgradeThatMissesAClassFailsWithoutStoppingTheStartup() throws Exception {
    productInformations.setFirstRun(false);
    updateNewProductionInformations(NEW_PRODUCT_INFORMATIONS_FILE);
    resetPreviousProductInformation(NEW_PRODUCT_INFORMATIONS_FILE);

    UpgradeProductPlugin failsWhileUpgrading = new UpgradeProductPlugin(socialPluginParams()) {
      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        throw new NoClassDefFoundError("org/exoplatform/MissingClass");
      }
    };
    failsWhileUpgrading.setName("UpgradePluginMissingAClass");
    UpgradeProductPlugin failsBeforeUpgrading = new UpgradeProductPlugin(socialPluginParams()) {
      @Override
      public void beforeUpgrade() {
        throw new NoClassDefFoundError("org/exoplatform/MissingClass");
      }

      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        // Not reached
      }
    };
    failsBeforeUpgrading.setName("UpgradePluginMissingAClassBefore");
    UpgradeProductPlugin nextUpgrade = new UpgradeProductPlugin(socialPluginParams()) {
      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        // Nothing to upgrade
      }
    };
    nextUpgrade.setName("UpgradePluginAfterTheFailedOnes");
    upgradeService.addUpgradePlugin(failsWhileUpgrading);
    upgradeService.addUpgradePlugin(failsBeforeUpgrading);
    upgradeService.addUpgradePlugin(nextUpgrade);

    upgradeService.start();

    assertNull(storedRecord(failsWhileUpgrading.getName()));
    assertNull(storedRecord(failsBeforeUpgrading.getName()));
    assertEquals("1.0-M5;1", storedRecord(nextUpgrade.getName()));
  }

  public void testAsynchronousUpgradeThatFailsBeforeItRunsIsLogged() throws Exception {
    productInformations.setFirstRun(false);
    updateNewProductionInformations(NEW_PRODUCT_INFORMATIONS_FILE);
    resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);

    InitParams params = socialPluginParams();
    ValueParam param = new ValueParam();
    param.setName(UpgradeProductPlugin.UPGRADE_PLUGIN_ASYNC);
    param.setValue("true");
    params.addParameter(param);
    UpgradeProductPlugin failsBeforeUpgrading = new UpgradeProductPlugin(params) {
      @Override
      public void beforeUpgrade() {
        throw new NoClassDefFoundError("org/exoplatform/MissingClass");
      }

      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        // Not reached
      }
    };
    failsBeforeUpgrading.setName("UpgradePluginAsynchronousMissingAClassBefore");
    upgradeService.addUpgradePlugin(failsBeforeUpgrading);

    CountDownLatch logged = new CountDownLatch(1);
    AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
      @Override
      protected void append(ILoggingEvent event) {
        if (event.getLevel() == Level.ERROR && event.getFormattedMessage().contains(failsBeforeUpgrading.getName())) {
          logged.countDown();
        }
      }
    };
    appender.start();
    Logger logger = (Logger) LoggerFactory.getLogger(UpgradeProductService.class);
    logger.addAppender(appender);
    try {
      upgradeService.start();

      // The upgrade runs on a thread of the service
      assertTrue(logged.await(10, TimeUnit.SECONDS));
    } finally {
      logger.detachAppender(appender);
    }
  }

  public void testFormerVersionIsRecordedBeforeTheUpgradeOfAVersionChange() throws Exception {
    productInformations.setFirstRun(false);
    updateNewProductionInformations(NEW_PRODUCT_INFORMATIONS_FILE);
    resetPreviousProductInformation(OLD_PRODUCT_INFORMATIONS_FILE);

    List<String> recordsSeenByTheUpgrade = new ArrayList<>();
    UpgradeProductPlugin upgradeProductPlugin = new UpgradeProductPlugin(socialPluginParams()) {
      @Override
      public void processUpgrade(String oldVersion, String newVersion) {
        recordsSeenByTheUpgrade.add(storedRecord(getName()));
      }
    };
    upgradeProductPlugin.setName("UpgradePluginOfAVersionChange");
    upgradeService.addUpgradePlugin(upgradeProductPlugin);

    upgradeService.start();

    assertEquals(List.of("1.0-M1;0"), recordsSeenByTheUpgrade);
    assertEquals("1.0-M5;1", storedRecord(upgradeProductPlugin.getName()));
  }

  public void testUpgradeStatus() {
    InitParams params;
    ValueParam param;

    // Create upgrade plugin for portal
    params = new InitParams();
    param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.portal");
    params.addParameter(param);

    param = new ValueParam();
    param.setName("plugin.execution.order");
    param.setValue("1");
    params.addParameter(param);

    UpgradePluginFromVersionZERO upgradePortalPlugin = new UpgradePluginFromVersionZERO(params);
    upgradePortalPlugin.setName("portalUpgrade");

    // Create upgrade plugin for Social
    params = new InitParams();
    param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.platform");
    params.addParameter(param);

    SettingService settingService = container.getComponentInstanceOfType(SettingService.class);
    assertNotNull("SettingService is not configured", settingService);

    UpgradePluginStatus upgradeStatus = new UpgradePluginStatus(settingService, params);
    upgradeStatus.setName("statusUpgrade");

    assertTrue("Status should be != COMPLETED", upgradeStatus.shouldProceedToUpgrade("", ""));
    upgradeStatus.processUpgrade("", "");
    assertTrue("Status should be != COMPLETED even after upgrade completion AND UpdateStatusAfterUpgrade = false",
               upgradeStatus.shouldProceedToUpgrade("", ""));
    upgradeStatus.setUpdateStatusAfterUpgrade(true);
    upgradeStatus.processUpgrade("", "");
    assertFalse("Status should be == COMPLETED after upgrade completion AND UpdateStatusAfterUpgrade = true",
                upgradeStatus.shouldProceedToUpgrade("", ""));
  }

  @Override
  public void tearDown() throws Exception {
    upgradeService.getUpgradePlugins().clear();
    try {
      updateNewProductionInformations(NEW_PRODUCT_INFORMATIONS_FILE);
      settingService.remove(UpgradeProductService.UPGRADE_PRODUCT_CONTEXT);
    } catch (Exception e) {
      fail(e);
    }
    super.tearDown();
  }

  public static class UpgradePluginAsynchronous extends UpgradeProductPlugin {

    public static AtomicLong COUNT               = new AtomicLong(0);

    public static boolean    PROCESSED;

    public Lock              executeParentThread = new Lock();

    public Lock              executePluginLock   = new Lock();

    public UpgradePluginAsynchronous(InitParams initParams) {
      super(initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      executePluginLock.lock();
      try {
        PROCESSED = true;
        COUNT.incrementAndGet();
      } finally {
        executePluginLock.unlock();
        executeParentThread.unlock();
      }
    }
  }

  public static class UpgradePluginWithTargetVersion extends UpgradeProductPlugin {

    public static final AtomicLong COUNT = new AtomicLong(0);

    public static boolean          PROCESSED;

    public UpgradePluginWithTargetVersion(InitParams initParams) {
      super(initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      PROCESSED = true;
      COUNT.incrementAndGet();
    }
  }

  public static class UpgradePluginExecutedOnce extends UpgradeProductPlugin {

    public static boolean PROCESSED;

    public UpgradePluginExecutedOnce(InitParams initParams) {
      super(initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      PROCESSED = true;
    }
  }

  public static class UpgradePluginErrorFirstCall extends UpgradeProductPlugin {

    public static AtomicLong COUNT = new AtomicLong(0);

    public static boolean    PROCESSED;

    public UpgradePluginErrorFirstCall(InitParams initParams) {
      super(initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      if (COUNT.incrementAndGet() == 1) {
        throw new RuntimeException("EXPECTED EXCEPTION");
      }
      PROCESSED = true;
    }
  }

  public static class UpgradePluginFromVersionZERO extends UpgradeProductPlugin {
    public UpgradePluginFromVersionZERO(InitParams initParams) {
      super(initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      versions.add(newVersion + "-ZERO-Version");
    }

    @Override
    public boolean shouldProceedToUpgrade(String newVersion, String previousVersion) {
      if (previousVersion.equals("0"))
        return true;
      return false;
    }

  }

  public static class UpgradePluginFromVersionX extends UpgradeProductPlugin {

    public UpgradePluginFromVersionX(InitParams initParams) {
      super(initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      versions.add(newVersion + "-X-Version");
    }

    @Override
    public boolean shouldProceedToUpgrade(String newVersion, String previousVersion) {
      if (!previousVersion.equals("0"))
        return true;
      return false;
    }
  }

  public static class UpgradePluginStatus extends UpgradeProductPlugin {

    private static final String MIGRATION_STATUS_COMPLETED = "COMPLETED";

    private static final String MIGRATION_STATUS           = "Migration_STATUS";

    boolean                     updateStatusAfterUpgrade   = false;

    public UpgradePluginStatus(SettingService settingService, InitParams initParams) {
      super(settingService, initParams);
    }

    @Override
    public void processUpgrade(String oldVersion, String newVersion) {
      try {
        if (updateStatusAfterUpgrade) {
          storeValueForPlugin(MIGRATION_STATUS, MIGRATION_STATUS_COMPLETED);
        }
      } catch (Exception e) {
        fail(e);
      }
    }

    @Override
    public boolean shouldProceedToUpgrade(String newVersion, String previousVersion) {
      String migrationstatus = getValue(MIGRATION_STATUS);
      return StringUtils.isBlank(migrationstatus) || !MIGRATION_STATUS_COMPLETED.equals(migrationstatus);
    }

    public void setUpdateStatusAfterUpgrade(boolean updateStatusAfterUpgrade) {
      this.updateStatusAfterUpgrade = updateStatusAfterUpgrade;
    }

    public boolean isUpdateStatusAfterUpgrade() {
      return updateStatusAfterUpgrade;
    }
  }

  public static class Lock {
    private boolean locked = false;

    public synchronized void lock() {
      try {
        while (locked) {
          wait();
        }
      } catch (InterruptedException e) {
        throw new RuntimeException("Wait was interrupted unexpectly", e);
      }
      locked = true;
    }

    public synchronized void unlock() {
      locked = false;
      notify();
    }

    public boolean isLocked() {
      return locked;
    }
  }

  private InitParams socialPluginParams() {
    InitParams params = new InitParams();
    ValueParam param = new ValueParam();
    param.setName("product.group.id");
    param.setValue("org.exoplatform.social");
    params.addParameter(param);
    return params;
  }

  private String storedRecord(String pluginName) {
    SettingValue<?> storedValue = settingService.get(UpgradeProductService.UPGRADE_PRODUCT_CONTEXT,
                                                     Scope.APPLICATION.id(pluginName),
                                                     "UPGRADE_PLUGIN_VERSION");
    return storedValue == null ? null : storedValue.getValue().toString();
  }

  private void resetPreviousProductInformation(String filePath) throws Exception {
    InputStream oldVersionsContentIS = configurationManager.getInputStream(filePath);
    Properties properties = new Properties();
    properties.load(oldVersionsContentIS);
    productInformations.initProductInformation(properties);
    productInformations.storeProductInformation(productInformations.getProductInformation());
  }

  private void updateNewProductionInformations(String filePath) {
    try {
      InputStream newVersionsContentIS = configurationManager.getInputStream(filePath);
      byte[] binaries = new byte[newVersionsContentIS.available()];
      newVersionsContentIS.read(binaries);
      Properties properties = new Properties();
      properties.load(new ByteArrayInputStream(binaries));
      productInformations.setProductInformationProperties(properties);
    } catch (Exception e) {
      fail(e);
    }
  }
}
