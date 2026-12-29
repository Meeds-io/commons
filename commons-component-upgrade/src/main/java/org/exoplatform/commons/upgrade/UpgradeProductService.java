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

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import jakarta.servlet.ServletContext;

import org.apache.commons.lang3.StringUtils;

import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.cluster.StartableClusterAware;
import org.exoplatform.commons.info.MissingProductInformationException;
import org.exoplatform.commons.info.ProductInformations;
import org.exoplatform.commons.utils.PropertyManager;
import org.exoplatform.commons.version.util.VersionComparator;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.RootContainer.PortalContainerPostInitTask;
import org.exoplatform.container.component.RequestLifeCycle;
import org.exoplatform.container.xml.InitParams;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

public class UpgradeProductService implements StartableClusterAware {

  public static final Context              UPGRADE_PRODUCT_CONTEXT       = Context.GLOBAL.id("UPGRADE_PRODUCT_CONTEXT");

  private static final Log                 LOG                           = ExoLogger.getLogger(UpgradeProductService.class);

  private static final String              UPGRADE_PLUGIN_VERSION_KEY    = "UPGRADE_PLUGIN_VERSION";

  private static final String              PLUGINS_ORDER                 = "commons.upgrade.plugins.order";

  private static final String              PROCEED_UPGRADE_FIRST_RUN_KEY = "proceedUpgradeWhenFirstRun";

  private static final String              PRODUCT_VERSION_ZERO          = "0";

  private ExecutorService executorService = Executors.newCachedThreadPool();

  /** Set by {@link #stop()}: no upgrade is started after it */
  private volatile boolean stopped;

  private PortalContainer portalContainer;

  private SettingService settingService;

  private List<UpgradeProductPlugin> upgradePlugins = new ArrayList<>();
  private Set<UpgradeProductPlugin> allUpgradePlugins= new HashSet<>();
  private ProductInformations productInformations = null;
  private boolean proceedUpgradeFirstRun = false;

  private Comparator<UpgradeProductPlugin> pluginsComparator             = null;

  public UpgradeProductService(PortalContainer portalContainer,
                               ProductInformations productInformations,
                               SettingService settingService,
                               InitParams initParams) {
    this.portalContainer = portalContainer;
    this.productInformations = productInformations;
    this.settingService = settingService;
    if (!initParams.containsKey(PROCEED_UPGRADE_FIRST_RUN_KEY)) {
      LOG.warn("init param '" + PROCEED_UPGRADE_FIRST_RUN_KEY + "' isn't set, use default value (" + proceedUpgradeFirstRun
              + "). Don't proceed upgrade when this service will run for the first time.");
    } else {
      proceedUpgradeFirstRun = Boolean.parseBoolean(initParams.getValueParam(PROCEED_UPGRADE_FIRST_RUN_KEY).getValue());
    }
    // Gets the execution order property: "commons.upgrade.plugins.order".
    String pluginsOrder = PropertyManager.getProperty(PLUGINS_ORDER);

    if (StringUtils.isBlank(pluginsOrder)) {
      // Use plugin execution order of plugins if PLUGINS_ORDER parameter not set
      LOG.info("Property '{}' wasn't set, use execution order of each plugin.", PLUGINS_ORDER);
      pluginsComparator = new Comparator<UpgradeProductPlugin>() {
        public int compare(UpgradeProductPlugin o1, UpgradeProductPlugin o2) {
          int index1 = o1.getPluginExecutionOrder();
          index1 = index1 <= 0 ? upgradePlugins.size() : index1;
          int index2 = o2.getPluginExecutionOrder();
          index2 = index2 <= 0 ? upgradePlugins.size() : index2;
          return index1 - index2;
        }
      };
    } else {
      // If PLUGINS_ORDER parameter is set, use it and ignore plugin execution order
      final List<String> pluginsOrderList = Arrays.asList(pluginsOrder.split(","));
      pluginsComparator = new Comparator<UpgradeProductPlugin>() {
        public int compare(UpgradeProductPlugin o1, UpgradeProductPlugin o2) {
          int index1 = pluginsOrderList.indexOf(o1.getName());
          index1 = index1 < 0 ? upgradePlugins.size() : index1;
          int index2 = pluginsOrderList.indexOf(o2.getName());
          index2 = index2 < 0 ? upgradePlugins.size() : index2;
          return index1 - index2;
        }
      };
    }
  }

  /**
   * Method called by eXo Kernel to inject upgrade plugins
   *
   * @param upgradeProductPlugin
   */
  public void addUpgradePlugin(UpgradeProductPlugin upgradeProductPlugin) {
    // add only enabled plugins
    if (upgradeProductPlugin.isEnabled()) {
      if (upgradePlugins.contains(upgradeProductPlugin)) {
        LOG.warn("Duplicated upgrade plugin '{}'.", upgradeProductPlugin.getName());
      } else {
        LOG.info("Add Product UpgradePlugin '{}'", upgradeProductPlugin.getName());
        upgradePlugins.add(upgradeProductPlugin);
        allUpgradePlugins.add(upgradeProductPlugin);
      }
    } else {
      LOG.info("UpgradePlugin: name = '{}' is disabled.", upgradeProductPlugin.getName());
    }
  }

  /**
   * This method is called by eXo Kernel when starting the parent
   * ExoContainer
   */
  public void start() {
    // Make sure that related services are started before starting this service
    productInformations.start();
    if (productInformations.isFirstRun()) {
      LOG.info("Proceed upgrade on first run = {}", proceedUpgradeFirstRun);

      // If first run of upgrade API, and if disabled on first run, ignore
      // plugins
      if (!proceedUpgradeFirstRun) {
        LOG.info("Ignore all upgrade plugins");
        for (UpgradeProductPlugin upgradeProductPlugin : allUpgradePlugins) {
          // Mark Plugin as executed to avoid that the plugin is executed future
          // version upgrade
          String currentProductPluginVersion = getCurrentVersion(upgradeProductPlugin);
          UpgradePluginExecutionContext currenUpgradePluginExecutionContext =
                                                                            new UpgradePluginExecutionContext(currentProductPluginVersion,
                                                                                                              0);
          storeUpgradePluginVersion(upgradeProductPlugin, currenUpgradePluginExecutionContext);
        }
        return;
      }

      // If first run, set previous version to 0
      productInformations.setPreviousVersionsIfFirstRun(PRODUCT_VERSION_ZERO);
    }

    // Sort the upgrade Plugins to use the execution order
    Collections.sort(upgradePlugins, pluginsComparator);

    LOG.info("Start transparent upgrade framework");

    // If the upgradePluginNames array contains less elements than
    // the upgradePlugins list, execute these remaining plugins.
    for (UpgradeProductPlugin upgradeProductPlugin : upgradePlugins) {
      if (stopped) {
        break;
      }
      try {
        // Get stored version for this specific Upgrade Plugin from
        // SettingService
        UpgradePluginExecutionContext previousUpgradePluginExecutionContext =
                                                                            getPreviousUpgradePluginVersion(upgradeProductPlugin);
        String previousUpgradePluginVersion =
                                            previousUpgradePluginExecutionContext == null ? null
                                                                                          : previousUpgradePluginExecutionContext.getVersion();
        // If the specific version is null, get it from GroupId, to store it in
        // SettingService when it isn't the running version
        // The retrieval from GroupId will not be done if checkGroupIdVersion
        // == null
        String previousGroupVersion = getPreviousVersionByGroupId(upgradeProductPlugin);

        String previousVersion = StringUtils.isBlank(previousUpgradePluginVersion) ? previousGroupVersion
                                                                                   : previousUpgradePluginVersion;

        // Get current running version
        String currentVersion = getCurrentVersion(upgradeProductPlugin);

        // The plugin will determine if it should proceed to upgrade
        if (upgradeProductPlugin.shouldProceedToUpgrade(currentVersion,
                                                        previousGroupVersion,
                                                        previousUpgradePluginExecutionContext)) {
          // Nothing is recorded for an upgrade that isn't started
          if (stopped) {
            break;
          }
          // Record the version the plugin upgrades from, for a plugin that has
          // no record yet. A successful upgrade replaces it with the running
          // version. When both are the same, nothing is recorded here: every
          // later start would take the upgrade as done at that version, though
          // it failed or never ran.
          if (StringUtils.isBlank(previousUpgradePluginVersion)) {
            previousUpgradePluginExecutionContext = new UpgradePluginExecutionContext(previousGroupVersion, 0);
            if (!VersionComparator.isSame(previousGroupVersion, currentVersion)) {
              storeUpgradePluginVersion(upgradeProductPlugin, previousUpgradePluginExecutionContext);
            }
          }

          // Proceed to upgrade upgrade plugin
          LOG.info("Proceed upgrade the plugin (async = {}): name = {} from version {} to {}",
                   upgradeProductPlugin.isAsyncUpgradeExecution(),
                   upgradeProductPlugin.getName(),
                   previousVersion,
                   currentVersion);
          if (upgradeProductPlugin.isAsyncUpgradeExecution()) {
            final UpgradePluginExecutionContext previousUpgradePluginExecutionContextFinal =
                                                                                           previousUpgradePluginExecutionContext;
            if (portalContainer.isStarted()) {
              proceedToUpgradeAsync(upgradeProductPlugin,
                                    previousVersion,
                                    currentVersion,
                                    previousUpgradePluginExecutionContextFinal);
            } else {
              PortalContainer.addInitTask(portalContainer.getPortalContext(), new PortalContainerPostInitTask() {
                public void execute(ServletContext context, PortalContainer portalContainer) {
                  proceedToUpgradeAsync(upgradeProductPlugin,
                                        previousVersion,
                                        currentVersion,
                                        previousUpgradePluginExecutionContextFinal);
                }
              });
            }
          } else if (!stopped) {
            // Tested again: the stop can come while the upgrade was prepared
            proceedToUpgrade(upgradeProductPlugin, currentVersion, previousVersion, previousUpgradePluginExecutionContext);
          }
        } else {
          LOG.info("Ignore upgrade plugin {} from version {} to {}",
                   upgradeProductPlugin.getName(),
                   previousVersion,
                   currentVersion);
        }
      } catch (Exception | LinkageError e) {
        logUpgradeFailure(upgradeProductPlugin, e);
      }
    }
    if (stopped) {
      if (productInformations.isFirstRun()) {
        // The running version is stored already: a later start reads it as the former one
        LOG.warn("The upgrade service is stopped on a first run: the upgrade plugins not reached,"
            + " whose target version isn't above the running one, aren't run later");
      } else {
        LOG.warn("The upgrade service is stopped: the upgrade plugins left are run at a next startup,"
            + " and the product information isn't stored");
      }
      return;
    }
    try {
      productInformations.initProductInformation(productInformations.getProductInformationProperties());
      productInformations.storeProductInformation(productInformations.getProductInformation());
    } catch (Exception e) {
      LOG.error("Error while executing upgrade plugins", e);
    }
  }

  /**
   * {@inheritDoc}
   * <p>
   * No upgrade is started once it is called: those under way go to their end.
   */
  @Override
  public void stop() {
    stopped = true;
    executorService.shutdown();
  }

  /**
   * {@inheritDoc}
   * <p>
   * The asynchronous upgrades that were submitted go on after {@link #stop()}.
   */
  @Override
  public boolean isStopped() {
    return executorService.isTerminated();
  }

  @Override
  public boolean isDone() {
    // Avoid start this service in other cluster nodes
    return false;
  }

  public List<UpgradeProductPlugin> getUpgradePlugins() {
    return upgradePlugins;
  }

  private void proceedToUpgrade(UpgradeProductPlugin upgradeProductPlugin, String currentVersion, String previousVersion, UpgradePluginExecutionContext upgradePluginExecutionContext) {
    upgradeProductPlugin.beforeUpgrade();
    try {
      upgradeProductPlugin.processUpgrade(previousVersion, currentVersion);

      upgradePluginExecutionContext.setExecutionCount(upgradePluginExecutionContext.getExecutionCount() + 1);
      upgradePluginExecutionContext.setVersion(currentVersion);
      storeUpgradePluginVersion(upgradeProductPlugin, upgradePluginExecutionContext);
      LOG.info("Upgrade of plugin {} completed.", upgradeProductPlugin.getName());
    } catch (Exception | LinkageError e) {
      logUpgradeFailure(upgradeProductPlugin, e);
    } finally {
      upgradeProductPlugin.afterUpgrade();
    }
  }

  private void logUpgradeFailure(UpgradeProductPlugin upgradeProductPlugin, Throwable e) {
    LOG.error("Error while upgrading plugin with name '" + upgradeProductPlugin.getName()
        + "'. The upgrade plugin will attempt again next startup.", e);
  }

  private String getCurrentVersion(UpgradeProductPlugin upgradeProductPlugin) {
    String currentUpgradePluginVersion = null;
    try {
      currentUpgradePluginVersion = productInformations.getVersion(upgradeProductPlugin.getName());
    } catch (MissingProductInformationException e) {
      try {
        currentUpgradePluginVersion = productInformations.getVersion(upgradeProductPlugin.getProductGroupId());
      } catch (MissingProductInformationException e1) {
        currentUpgradePluginVersion = PRODUCT_VERSION_ZERO;
      }
    }
    if (isDevelopmentVersion(currentUpgradePluginVersion)) {
      currentUpgradePluginVersion = addDevelopmentVersionSuffix(currentUpgradePluginVersion, false);
    }
    return currentUpgradePluginVersion;
  }

  private String getPreviousVersionByGroupId(UpgradeProductPlugin upgradeProductPlugin) {
    String previousUpgradePluginVersion;
    try {
      previousUpgradePluginVersion = productInformations.getPreviousVersion(upgradeProductPlugin.getName());
    } catch (MissingProductInformationException e) {
      try {
        previousUpgradePluginVersion = productInformations.getPreviousVersion(upgradeProductPlugin.getProductGroupId());
      } catch (MissingProductInformationException e1) {
        previousUpgradePluginVersion = PRODUCT_VERSION_ZERO;
      }
    }
    if (StringUtils.isBlank(previousUpgradePluginVersion)) {
      previousUpgradePluginVersion = PRODUCT_VERSION_ZERO;
    } else if (isDevelopmentVersion(previousUpgradePluginVersion)) {
      previousUpgradePluginVersion = addDevelopmentVersionSuffix(previousUpgradePluginVersion, true);
    }
    return previousUpgradePluginVersion;
  }

  private boolean isDevelopmentVersion(String version) {
    return version.contains("SNAPSHOT");
  }

  private String addDevelopmentVersionSuffix(String version, boolean previous) {
    try {
      version += "-rev" + (previous ? productInformations.getPreviousBuildNumber()
                                    : productInformations.getBuildNumber());
    } catch (MissingProductInformationException e) {
      LOG.debug("Can't get build number from product information service", e);
    }
    return version;
  }

  private void storeUpgradePluginVersion(UpgradeProductPlugin upgradeProductPlugin, UpgradePluginExecutionContext upgradePluginExecution) {
    if (upgradePluginExecution == null) {
      throw new IllegalArgumentException("UpgradePluginExecution is null");
    }
    Scope upgradePluginScope = getUpgradePluginScope(upgradeProductPlugin);
    settingService.set(UPGRADE_PRODUCT_CONTEXT, upgradePluginScope, UPGRADE_PLUGIN_VERSION_KEY, SettingValue.create(upgradePluginExecution.toString()));
  }

  private UpgradePluginExecutionContext getPreviousUpgradePluginVersion(UpgradeProductPlugin upgradeProductPlugin) {
    Scope upgradePluginScope = getUpgradePluginScope(upgradeProductPlugin);
    SettingValue<?> upgradePluginVersion = settingService.get(UPGRADE_PRODUCT_CONTEXT, upgradePluginScope, UPGRADE_PLUGIN_VERSION_KEY);
    return upgradePluginVersion == null ? null : new UpgradePluginExecutionContext(upgradePluginVersion.getValue().toString());
  }

  private Scope getUpgradePluginScope(UpgradeProductPlugin upgradeProductPlugin) {
    return Scope.APPLICATION.id(upgradeProductPlugin.getName());
  }

  private void proceedToUpgradeAsync(UpgradeProductPlugin upgradeProductPlugin,
                                     String previousVersion,
                                     String currentVersion,
                                     final UpgradePluginExecutionContext previousUpgradePluginExecutionContextFinal) {
    if (stopped) {
      logNotRun(upgradeProductPlugin);
      return;
    }
    try {
      executorService.execute(() -> {
        ExoContainerContext.setCurrentContainer(portalContainer);
        RequestLifeCycle.begin(portalContainer);
        try {
          proceedToUpgrade(upgradeProductPlugin,
                           currentVersion,
                           previousVersion,
                           previousUpgradePluginExecutionContextFinal);
        } catch (Exception | LinkageError e) {
          // beforeUpgrade and afterUpgrade fail out of the upgrade's own catch,
          // and nothing else would log it on this thread
          logUpgradeFailure(upgradeProductPlugin, e);
        } finally {
          RequestLifeCycle.end();
        }
      });
    } catch (RejectedExecutionException e) {
      // Stopped after the test above: raised during the startup, it would end it
      logNotRun(upgradeProductPlugin);
    }
  }

  private void logNotRun(UpgradeProductPlugin upgradeProductPlugin) {
    LOG.warn("The upgrade service is stopped: the upgrade plugin {} isn't run here, it is run at a next startup",
             upgradeProductPlugin.getName());
  }

}
