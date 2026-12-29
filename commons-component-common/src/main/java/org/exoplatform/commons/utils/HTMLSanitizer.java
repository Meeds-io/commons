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
package org.exoplatform.commons.utils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.owasp.html.AttributePolicy;
import org.owasp.html.CssSchema;
import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.HtmlSanitizer;
import org.owasp.html.HtmlStreamEventReceiver;
import org.owasp.html.HtmlStreamRenderer;

import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;

/**
 * Prevent XSS/XEE attacks by encoding user HTML inputs. This class will be used
 * to encode data in in presentation layer.
 *
 */

abstract public class HTMLSanitizer {

  // Some common regular expression definitions.

  // The 16 colors defined by the HTML Spec (also used by the CSS Spec)
  private static final Pattern                                                COLOR_NAME                = Pattern.compile("(?:aqua|black|blue|fuchsia|gray|grey|green|lime|maroon|navy|olive|purple"
                                                                                                           + "|red|silver|teal|white|yellow)");

  // HTML/CSS Spec allows 3 or 6 digit hex to specify color
  private static final Pattern                                                COLOR_CODE               = Pattern.compile("(?:#(?:[0-9a-fA-F]{3}(?:[0-9a-fA-F]{3})?))");

  private static final Pattern                                                NUMBER_OR_PERCENT        = Pattern.compile("[0-9]+%?");

  private static final Pattern                                                HTML_ID                  = Pattern.compile("[a-zA-Z0-9\\:\\-_\\.]+");

  // force non-empty with a '+' at the end instead of '*'
  private static final Pattern                                                HTML_TITLE               = Pattern.compile("[\\p{L}\\p{N}\\s\\-_',:\\[\\]!\\./\\\\\\(\\)&]*");

  private static final Pattern                                                IMAGE_ROLE               = Pattern.compile("img");

  private static final Pattern                                                HTML_CLASS               = Pattern.compile("[a-zA-Z0-9\\s,\\-_]+");

  // URLs are accepted decoded as well as percent-encoded: some browsers (Safari) copy them
  // with raw spaces, accents and typographic punctuation (quotes \p{Pi}\p{Pf}, dashes \p{Pd})
  private static final Pattern                                                ONSITE_URL               = Pattern.compile("(?:[\\p{L}\\p{N} \\\\\\.\\#@\\$%\\+&;\\-_~,\\?=/!:'\\p{Pi}\\p{Pf}\\p{Pd}]+|\\#(\\w)+)");

  private static final Pattern                                                OFFSITE_URL              = Pattern.compile("\\s*(?:(?:ht|f)tps?:\\/\\/|mailto:)[\\p{L}\\p{N}][\\p{L}\\p{N} \\p{Zs}\\.\\[\\]\\#@\\$%\\+&;:\\-_~,\\?=\\/!\\(\\)\\*'\\p{Pi}\\p{Pf}\\p{Pd}]*+\\s*");

  private static final Pattern                                                NUMBER                   = Pattern.compile("[+-]?(?:(?:[0-9]+(?:\\.[0-9]*)?)|\\.[0-9]+)");

  private static final Pattern                                                NAME                     = Pattern.compile("[a-zA-Z0-9\\-_\\$]+");

  private static final Pattern                                                ALIGN                    = Pattern.compile("(?i)center|left|right|justify|char");

  private static final Pattern                                                VALIGN                   = Pattern.compile("(?i)baseline|bottom|middle|top");

  private static final Predicate<String>                                      COLOR_NAME_OR_COLOR_CODE = matchesEither(COLOR_NAME,
                                                                                                                       COLOR_CODE);

  private static final Predicate<String>                                      ONSITE_OR_OFFSITE_URL    = matchesEither(ONSITE_URL,
                                                                                                                       OFFSITE_URL);

  private static final Pattern                                                HISTORY_BACK             = Pattern.compile("(?:javascript:)?\\Qhistory.go(-1)\\E");

  private static final Pattern                                                ONE_CHAR                 = Pattern.compile(".?",
                                                                                                                         Pattern.DOTALL);

  @SuppressWarnings("unchecked")
  private static final Collection<String>                                     CUSTOM_ALLOWED_STYLES    =
                                                                                                    (Collection<String>) CollectionUtils.union(CssSchema.DEFAULT.allowedProperties(),
                                                                                                                                               Arrays.asList(new String[]{"float", "display", "clear", "position", "left", "top"}));

  /**
   * The permission-policy features an embedded player needs <em>to render the media</em>.
   * That is the criterion, and it is narrower than "whatever the provider asks for": the
   * question is not whether a feature is denied by default, which is true of almost all of
   * them, but what the framed origin could do to the visitor with it. A note or article
   * body is authored by any platform user, the origins it may embed are only as trustworthy
   * as the configured {@link #IFRAME_ALLOWED_HOSTS_PROPERTY} list, and the same policy
   * governs ten repos' content.
   * <p>
   * Granted: <code>autoplay</code>, <code>encrypted-media</code> (DRM playback),
   * <code>fullscreen</code>, and <code>picture-in-picture</code> — whose default allow-list
   * is already <code>*</code>, so listing it grants nothing and is kept only for fidelity
   * with the attribute as emitted. Three grants and one no-op, in other words.
   * <p>
   * Refused, although providers ask for every one of them, because each hands the framed
   * origin a capability that reaches the visitor — even where it also serves a rendering
   * purpose, as the sensors do for 360-degree playback; where both are true, refusal wins.
   * Each is one entry away from being restored, which needs its trade-off written down:
   * <ul>
   * <li><code>clipboard-write</code> — writes the visitor's clipboard. Cost of refusing: a
   * player's in-frame "copy link" button.</li>
   * <li><code>web-share</code> — hands the platform share sheet to the framed origin with
   * content of its choosing (default allow-list <code>'self'</code>; unimplemented on
   * Chrome/Linux desktop, live on the mobile platforms where notes are read). Cost: the
   * in-player share button. Refused for the same reason as clipboard-write, which it
   * mirrors.</li>
   * <li><code>accelerometer</code>, <code>gyroscope</code> — the Generic Sensor API and
   * DeviceMotion/DeviceOrientation events, i.e. device-motion telemetry to a third-party
   * origin. Cost: 360-degree/VR orientation control, not playback and
   * not fullscreen.</li>
   * </ul>
   * Also refused, and not asked for by any of the three providers whose oEmbed output this
   * suite pins: <code>camera</code>,
   * <code>microphone</code>, <code>geolocation</code>, <code>display-capture</code>,
   * <code>payment</code>.
   */
  private static final Set<String>                                            ALLOWED_IFRAME_FEATURES   = Set.of("autoplay",
                                                                                                                 "encrypted-media",
                                                                                                                 "fullscreen",
                                                                                                                 "picture-in-picture");

  /**
   * The values accepted for the boolean <code>allowfullscreen</code> attribute. HTML §2.3.2
   * defines only three — absent, empty, or an ASCII case-insensitive match of the
   * attribute's own name, with no surrounding whitespace — and explicitly forbids
   * <code>true</code>/<code>false</code> on a boolean attribute. <code>true</code> is
   * tolerated here deliberately — a template engine rendering a boolean binding can
   * serialise it that way, and a browser reads any present <code>allowfullscreen</code> as
   * true whatever its value. <code>false</code> is dropped, which is the safe direction
   * even though HTML would read it as "attribute present, therefore true". Anything else is a producer's mistake and is dropped rather than echoed back,
   * because a note body is compiled as a Vue template, not only parsed as HTML.
   */
  private static final Pattern                                                ALLOW_FULL_SCREEN_VALUE   =
                                                                                                    Pattern.compile("(?i)^(|true|allowfullscreen)$");

  /**
   * Filters an iframe <code>allow</code> attribute down to {@link #ALLOWED_IFRAME_FEATURES}.
   * The value is a feature list. The providers' own oEmbed output carries bare feature
   * names (Dailymotion's is <code>autoplay; fullscreen; picture-in-picture; web-share</code>);
   * the origin-list form
   * <code>encrypted-media *; fullscreen *;</code> is what an oEmbed proxy such as iframely
   * emits after rewriting them. Each kept feature
   * is re-emitted without its origin allow-list, so it falls back to the spec default
   * <code>'src'</code> — the framed document itself, rather than the origins the author
   * listed. Note what that does and does not bound: the direct grant goes to the framed
   * origin only, and that origin may itself delegate the feature onward to whatever it
   * embeds (measured). The bound is on what a page author can grant, not on where the
   * capability ends up. Returns
   * <code>null</code> (drop the attribute) when nothing survives.
   * <p>
   * That <code>'src'</code> narrowing describes <strong>this attribute only</strong>. The
   * boolean <code>allowfullscreen</code> allowed alongside it is specified differently:
   * Permissions Policy §9.4 sets the container policy for <code>fullscreen</code> to the
   * special value <code>*</code> <em>when the <code>allow</code> attribute declares no
   * <code>fullscreen</code> entry of its own</em> — where both are present, the
   * <code>allow</code> entry stands and the boolean adds nothing. Chromium was measured to
   * narrow both shapes to <code>'src'</code> in practice. The two shapes are therefore not equivalent on paper.
   */
  private static final AttributePolicy                                        IFRAME_ALLOW_POLICY       =
                                                                                                    (elementName,
                                                                                                     attributeName,
                                                                                                     value) -> {
                                                                                                      if (value == null) {
                                                                                                        return null;
                                                                                                      }
                                                                                                      String features =
                                                                                                                      Arrays.stream(value.split(";"))
                                                                                                                            .map(String::trim)
                                                                                                                            .filter(feature -> !feature.isEmpty())
                                                                                                                            .map(feature -> feature.split("\\s+")[0].toLowerCase(Locale.ROOT))
                                                                                                                            .filter(ALLOWED_IFRAME_FEATURES::contains)
                                                                                                                            .distinct()
                                                                                                                            .collect(Collectors.joining("; "));
                                                                                                      return features.isEmpty() ? null : features;
                                                                                                    };

  private static final Log                                                    LOG                       = ExoLogger.getLogger(HTMLSanitizer.class);

  /**
   * System property holding the comma-separated host names an iframe <code>src</code> may
   * point to. An entry <code>*.example.com</code> allows every sub-domain of
   * <code>example.com</code>, at any depth, but not <code>example.com</code> itself. When
   * set, it replaces {@link #DEFAULT_IFRAME_ALLOWED_HOSTS}; set to an empty value, no iframe
   * keeps its <code>src</code>. A deployment that points the editors at another oEmbed
   * provider (<code>io.meeds.iframely.url</code>) lists that provider's iframe host here,
   * together with the defaults it still needs.
   */
  public static final String                                                  IFRAME_ALLOWED_HOSTS_PROPERTY = "io.meeds.sanitizer.iframe.allowedHosts";

  /**
   * The embed hosts whose iframes are kept when {@link #IFRAME_ALLOWED_HOSTS_PROPERTY} is
   * not set: <code>if-cdn.com</code>, where the editors' default oEmbed provider
   * (<code>ckeditor.iframe.ly</code>) hosts the iframe of the embeds it returns, YouTube's
   * and SoundCloud's included; <code>cdn.iframe.ly</code>, iframely's API iframe; and the
   * players of YouTube, Vimeo, Dailymotion and Calameo, for an iframe from those providers
   * that does not come through iframely.
   */
  public static final List<String>                                            DEFAULT_IFRAME_ALLOWED_HOSTS  = List.of("if-cdn.com",
                                                                                                                      "www.youtube.com",
                                                                                                                      "www.youtube-nocookie.com",
                                                                                                                      "player.vimeo.com",
                                                                                                                      "www.dailymotion.com",
                                                                                                                      "geo.dailymotion.com",
                                                                                                                      "v.calameo.com",
                                                                                                                      "cdn.iframe.ly");

  private static final Pattern                                                HOST_NAME                 = Pattern.compile("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?");

  /** One label of the domain of a <code>*.</code> entry. */
  private static final Pattern                                                HOST_LABEL                = Pattern.compile("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?");

  private static final String                                                 WILDCARD_PREFIX           = "*.";

  /**
   * The characters, among those a browser accepts unencoded in a URL and {@link URI}
   * refuses, that are percent-encoded before parsing; <code>&#92;</code> is not one of them
   * and stays refused.
   */
  private static final String                                                 URI_UNSAFE_CHARS          = " \"<>^`{|}";

  private static final AtomicReference<IframeAllowedHosts>                    IFRAME_ALLOWED_HOSTS      =
                                                                                                    new AtomicReference<>(new IframeAllowedHosts(null,
                                                                                                                                                 DEFAULT_IFRAME_ALLOWED_HOSTS));

  /** Drops an iframe <code>src</code> that {@link #isAllowedIframeSrc(String)} refuses. */
  private static final AttributePolicy                                        IFRAME_SRC_POLICY         =
                                                                                                    (elementName,
                                                                                                     attributeName,
                                                                                                     value) -> isAllowedIframeSrc(value) ? value
                                                                                                                                         : null;


  private static final CssSchema.Property                                     ASPECT_RATIO_PROPERTY       =
                                                                                                    new CssSchema.Property(5,
                                                                                                                           Set.of("auto",
                                                                                                                                  "inherit"),
                                                                                                                           Map.of());

  /**
   * The flex and grid layout properties a rich content may carry, so that columns laid out
   * by an editor or a template are kept. Each keeps the value grammar the library defines
   * for it (keywords, numbers, lengths, percentages, no URL), and the only functions kept
   * are <code>repeat()</code> and <code>minmax()</code>: <code>calc()</code>,
   * <code>fit-content()</code> and <code>var()</code> are dropped. The library's grammar
   * keeps the <code>fr</code> unit of grid tracks.
   */
  private static final List<String>                                           LAYOUT_STYLES               = List.of("flex-direction",
                                                                                                                    "flex-wrap",
                                                                                                                    "flex",
                                                                                                                    "flex-grow",
                                                                                                                    "flex-shrink",
                                                                                                                    "flex-basis",
                                                                                                                    "gap",
                                                                                                                    "row-gap",
                                                                                                                    "column-gap",
                                                                                                                    "justify-content",
                                                                                                                    "align-items",
                                                                                                                    "align-self",
                                                                                                                    "align-content",
                                                                                                                    "order",
                                                                                                                    "grid-template-columns",
                                                                                                                    "grid-template-rows",
                                                                                                                    "grid-column",
                                                                                                                    "grid-row");

  private static final Map<String, String>                                    LAYOUT_STYLE_FUNCTIONS      = Map.of("repeat(",
                                                                                                                   "repeat()",
                                                                                                                   "minmax(",
                                                                                                                   "minmax()");

  private static final Map<String, CssSchema.Property>                        LAYOUT_STYLE_PROPERTIES     = layoutStyleProperties();

  /** A policy definition that matches the minimal HTML that eXo allows. */
  public static final Function<HtmlStreamEventReceiver, HtmlSanitizer.Policy> POLICY_DEFINITION        = new HtmlPolicyBuilder()
                                                                                                       // Allow
                                                                                                       // these
                                                                                                       // tags.
                                                                                                       .allowAttributes("id")
                                                                                                                                .matching(HTML_ID)
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("class")
                                                                                                                                .matching(HTML_CLASS)
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("lang")
                                                                                                                                .matching(Pattern.compile("[a-zA-Z]{2,20}"))
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("title")
                                                                                                                                .matching(HTML_TITLE)
                                                                                                                                .globally()
                                                                                                                                .allowStyling(CssSchema.withProperties(CUSTOM_ALLOWED_STYLES))
                                                                                                                                .allowStyling(CssSchema.withProperties(Map.of("aspect-ratio",
                                                                                                                                                                                 ASPECT_RATIO_PROPERTY)))
                                                                                                                                .allowStyling(CssSchema.withProperties(LAYOUT_STYLE_PROPERTIES))
                                                                                                                                .allowAttributes("align")
                                                                                                                                .matching(ALIGN)
                                                                                                                                .onElements("p")
                                                                                                                                .allowAttributes("for")
                                                                                                                                .matching(HTML_ID)
                                                                                                                                .onElements("label")
                                                                                                                                .allowAttributes("color")
                                                                                                                                .matching(COLOR_NAME_OR_COLOR_CODE)
                                                                                                                                .onElements("font")
                                                                                                                                .allowAttributes("face")
                                                                                                                                .matching(Pattern.compile("[\\w;, \\-]+"))
                                                                                                                                .onElements("font")
                                                                                                                                .allowAttributes("size")
                                                                                                                                .matching(NUMBER)
                                                                                                                                .onElements("font")
                                                                                                                                .allowAttributes("href")
                                                                                                                                .matching(ONSITE_OR_OFFSITE_URL)
                                                                                                                                .onElements("a")
                                                                                                                                .allowStandardUrlProtocols()
                                                                                                                                .allowAttributes("data-identity-id")
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("data-role")
                                                                                                                                .globally()
                                                                                                                                // the text equivalent of an emoji: the label is kept only beside role="img" (see the span policy below)
                                                                                                                                .allowAttributes("role")
                                                                                                                                .matching(IMAGE_ROLE)
                                                                                                                                .onElements("span")
                                                                                                                                .allowAttributes("aria-label")
                                                                                                                                .matching(HTML_TITLE)
                                                                                                                                .onElements("span")
                                                                                                                                .allowAttributes("data-object")
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("nohref")
                                                                                                                                .onElements("a")
                                                                                                                                .allowAttributes("target")
                                                                                                                                .matching(true, "_blank")
                                                                                                                                .onElements("a")
                                                                                                                                .requireRelNofollowOnLinks()
                                                                                                                                .allowAttributes("name", "rel")
                                                                                                                                .matching(NAME)
                                                                                                                                .onElements("a")
                                                                                                                                .allowAttributes("onfocus",
                                                                                                                                        "onblur",
                                                                                                                                        "onclick",
                                                                                                                                        "onmousedown",
                                                                                                                                        "onmouseup")
                                                                                                                                .matching(HISTORY_BACK)
                                                                                                                                .onElements("a")
                                                                                                                                .allowStandardUrlProtocols()
                                                                                                                                .allowUrlProtocols("tel","ftp")
                                                                                                                                .requireRelNofollowOnLinks()
                                                                                                                                .allowAttributes("src")
                                                                                                                                .matching(ONSITE_OR_OFFSITE_URL)
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("archived_cke_uploadId")
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("src")
                                                                                                                                .matching(ONSITE_OR_OFFSITE_URL)
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("referrerpolicy", "data-plugin-name")
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("name")
                                                                                                                                .matching(NAME)
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("alt")
                                                                                                                                .matching(HTML_TITLE)
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("border",
                                                                                                                                        "hspace",
                                                                                                                                        "vspace")
                                                                                                                                .matching(NUMBER)
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("width", "height")
                                                                                                                                .matching(NUMBER_OR_PERCENT)
                                                                                                                                .onElements("img")
                                                                                                                                .allowAttributes("border",
                                                                                                                                        "cellpadding",
                                                                                                                                        "cellspacing")
                                                                                                                                .matching(NUMBER)
                                                                                                                                .onElements("table")
                                                                                                                                .allowAttributes("bgcolor")
                                                                                                                                .matching(COLOR_NAME_OR_COLOR_CODE)
                                                                                                                                .onElements("table")
                                                                                                                                .allowAttributes("background")
                                                                                                                                .matching(ONSITE_URL)
                                                                                                                                .onElements("table")
                                                                                                                                .allowAttributes("align")
                                                                                                                                .matching(ALIGN)
                                                                                                                                .onElements("table")
                                                                                                                                .allowAttributes("noresize")
                                                                                                                                .matching(Pattern.compile("(?i)noresize"))
                                                                                                                                .onElements("table")
                                                                                                                                .allowAttributes("summary")
                                                                                                                                .onElements("table")
                                                                                                                                .allowAttributes("background")
                                                                                                                                .matching(ONSITE_URL)
                                                                                                                                .onElements("td",
                                                                                                                                        "th",
                                                                                                                                        "tr")
                                                                                                                                .allowAttributes("bgcolor")
                                                                                                                                .matching(COLOR_NAME_OR_COLOR_CODE)
                                                                                                                                .onElements("td",
                                                                                                                                        "th")
                                                                                                                                .allowAttributes("abbr")
                                                                                                                                .matching(HTML_TITLE)
                                                                                                                                .onElements("td",
                                                                                                                                        "th")
                                                                                                                                .allowAttributes("axis",
                                                                                                                                        "headers")
                                                                                                                                .matching(NAME)
                                                                                                                                .onElements("td",
                                                                                                                                        "th")
                                                                                                                                .allowAttributes("scope")
                                                                                                                                .matching(Pattern.compile("(?i)(?:row|col)(?:group)?"))
                                                                                                                                .onElements("td",
                                                                                                                                        "th")
                                                                                                                                .allowAttributes("nowrap")
                                                                                                                                .onElements("td",
                                                                                                                                        "th")
                                                                                                                                .allowAttributes("height",
                                                                                                                                        "width")
                                                                                                                                .matching(NUMBER_OR_PERCENT)
                                                                                                                                .onElements("table",
                                                                                                                                        "td",
                                                                                                                                        "th",
                                                                                                                                        "tr",
                                                                                                                                        "img")
                                                                                                                                .allowAttributes("align")
                                                                                                                                .matching(ALIGN)
                                                                                                                                .onElements("thead",
                                                                                                                                        "tbody",
                                                                                                                                        "tfoot",
                                                                                                                                        "img",
                                                                                                                                        "td",
                                                                                                                                        "th",
                                                                                                                                        "tr",
                                                                                                                                        "colgroup",
                                                                                                                                        "col")
                                                                                                                                .allowAttributes("valign")
                                                                                                                                .matching(VALIGN)
                                                                                                                                .onElements("thead",
                                                                                                                                        "tbody",
                                                                                                                                        "tfoot",
                                                                                                                                        "td",
                                                                                                                                        "th",
                                                                                                                                        "tr",
                                                                                                                                        "colgroup",
                                                                                                                                        "col")
                                                                                                                                .allowAttributes("charoff")
                                                                                                                                .matching(NUMBER_OR_PERCENT)
                                                                                                                                .onElements("td",
                                                                                                                                        "th",
                                                                                                                                        "tr",
                                                                                                                                        "colgroup",
                                                                                                                                        "col",
                                                                                                                                        "thead",
                                                                                                                                        "tbody",
                                                                                                                                        "tfoot")
                                                                                                                                .allowAttributes("char")
                                                                                                                                .matching(ONE_CHAR)
                                                                                                                                .onElements("td",
                                                                                                                                        "th",
                                                                                                                                        "tr",
                                                                                                                                        "colgroup",
                                                                                                                                        "col",
                                                                                                                                        "thead",
                                                                                                                                        "tbody",
                                                                                                                                        "tfoot")
                                                                                                                                .allowAttributes("colspan",
                                                                                                                                        "rowspan")
                                                                                                                                .matching(NUMBER)
                                                                                                                                .onElements("td",
                                                                                                                                        "th")
                                                                                                                                .allowAttributes("span",
                                                                                                                                        "width")
                                                                                                                                .matching(NUMBER_OR_PERCENT)
                                                                                                                                .onElements("colgroup",
                                                                                                                                        "col")
                                                                                                                                .allowElements("a",
                                                                                                                                        "oembed",
                                                                                                                                        "label",
                                                                                                                                        "noscript",
                                                                                                                                        "h1",
                                                                                                                                        "h2",
                                                                                                                                        "h3",
                                                                                                                                        "h4",
                                                                                                                                        "h5",
                                                                                                                                        "h6",
                                                                                                                                        "p",
                                                                                                                                        "i",
                                                                                                                                        "b",
                                                                                                                                        "u",
                                                                                                                                        "s",
                                                                                                                                        "strong",
                                                                                                                                        "em",
                                                                                                                                        "small",
                                                                                                                                        "big",
                                                                                                                                        "pre",
                                                                                                                                        "code",
                                                                                                                                        "cite",
                                                                                                                                        "samp",
                                                                                                                                        "sub",
                                                                                                                                        "sup",
                                                                                                                                        "strike",
                                                                                                                                        "del",
                                                                                                                                        "tt",
                                                                                                                                        "center",
                                                                                                                                        "blockquote",
                                                                                                                                        "hr",
                                                                                                                                        "br",
                                                                                                                                        "col",
                                                                                                                                        "figure",
                                                                                                                                        "font",
                                                                                                                                        "map",
                                                                                                                                        "mark",
                                                                                                                                        "span",
                                                                                                                                        "div",
                                                                                                                                        "img",
                                                                                                                                        "ul",
                                                                                                                                        "ol",
                                                                                                                                        "li",
                                                                                                                                        "dd",
                                                                                                                                        "dt",
                                                                                                                                        "dl",
                                                                                                                                        "tbody",
                                                                                                                                        "thead",
                                                                                                                                        "tfoot",
                                                                                                                                        "table",
                                                                                                                                        "td",
                                                                                                                                        "th",
                                                                                                                                        "tr",
                                                                                                                                        "colgroup",
                                                                                                                                        "fieldset",
                                                                                                                                        "legend",
                                                                                                                                        "ins",
                                                                                                                                        "exo-wiki-children-pages",
                                                                                                                                        "exo-wiki-include-page",
                                                                                                                                        "content-link",
                                                                                                                                        "iframe")
                                                                                                                                .allowAttributes("page-name").onElements("exo-wiki-include-page")
                                                                                                                                .allowElements("figcaption")
                                                                                                                                .allowAttributes("class")
                                                                                                                                .matching(HTML_CLASS)
                                                                                                                                .onElements("figcaption")
                                                                                                                                 //Allows the named elements for xwiki input
                                                                                                                                .allowElements("wikiimage","wikilink","wikimacro")
                                                                                                                                .allowAttributes("wikiparam")
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("src")
                                                                                                                                .matching(IFRAME_SRC_POLICY)
                                                                                                                                .onElements("iframe")
                                                                                                                                // An iframe whose src was refused is dropped, not left as an empty frame
                                                                                                                                .allowElements((elementName,
                                                                                                                                                attributes) -> hasAttribute(attributes,
                                                                                                                                                                            "src") ? elementName
                                                                                                                                                                                   : null,
                                                                                                                                               "iframe")
                                                                                                                                // A span keeps role="img" and aria-label together, the text equivalent of the image it shows (an emoji): a
                                                                                                                                // label alone would relabel visible text for screen readers, and the role without a name would hide the glyph
                                                                                                                                // with nothing read in its place. The policy cannot see the span's content: a label kept beside role="img"
                                                                                                                                // names whatever the span holds.
                                                                                                                                .allowElements((elementName, attributes) -> {
                                                                                                                                  if (!hasAttribute(attributes, "role") || StringUtils.isBlank(getAttribute(attributes, "aria-label"))) {
                                                                                                                                    removeAttribute(attributes, "role");
                                                                                                                                    removeAttribute(attributes, "aria-label");
                                                                                                                                  }
                                                                                                                                  return elementName;
                                                                                                                                }, "span")
                                                                                                                                .allowAttributes("allow")
                                                                                                                                .matching(IFRAME_ALLOW_POLICY)
                                                                                                                                .onElements("iframe")
                                                                                                                                .allowAttributes("allowfullscreen")
                                                                                                                                .matching(ALLOW_FULL_SCREEN_VALUE)
                                                                                                                                .onElements("iframe")
                                                                                                                                .allowAttributes("frameborder")
                                                                                                                                .onElements("iframe")
                                                                                                                                .allowAttributes("contenteditable", "data-url")
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("v-identity-popover")
                                                                                                                                .globally()
                                                                                                                                .allowAttributes("is")
                                                                                                                                .globally()
                                                                                                                                .allowElements("caption")
                                                                                                                                .toFactory();

  /**
   * This service reads HTML from input forms and writes sanitized content to a
   * StringBuffer
   * 
   * @param html The <code>String</code> object
   * @return The sanitized HTML to store in DB layer
   */
  public static String sanitize(String html) {
    StringBuilder sb = new StringBuilder();
    // Set up an output channel to receive the sanitized HTML.
    HtmlStreamRenderer renderer = HtmlStreamRenderer.create(sb,
                                                            // Our HTML parser
                                                            // is very lenient,
                                                            // but this receives
                                                            // notifications on
                                                            // truly bizarre
                                                            // inputs.
                                                            x -> {
                                                              throw new AssertionError(x);
                                                            });

    // Use the policy defined above to sanitize the HTML.
    HtmlSanitizer.sanitize(html, POLICY_DEFINITION.apply(renderer));
    return sb.toString();
  }

  private static Map<String, CssSchema.Property> layoutStyleProperties() {
    List<String> names = new ArrayList<>(LAYOUT_STYLES);
    names.addAll(LAYOUT_STYLE_FUNCTIONS.values());
    CssSchema librarySchema = CssSchema.withProperties(names);
    Map<String, CssSchema.Property> properties = new HashMap<>();
    names.forEach(name -> {
      CssSchema.Property property = librarySchema.property(name);
      Map<String, String> functions = new HashMap<>(property.fnKeys());
      functions.keySet().retainAll(LAYOUT_STYLE_FUNCTIONS.keySet());
      properties.put(name, new CssSchema.Property(property.bits(), property.literals(), functions));
    });
    return properties;
  }

  /**
   * @return the host names an iframe <code>src</code> may point to: the
   *         {@value #IFRAME_ALLOWED_HOSTS_PROPERTY} system property when set, else
   *         {@link #DEFAULT_IFRAME_ALLOWED_HOSTS}
   */
  public static List<String> getAllowedIframeHosts() {
    String value = PropertyManager.getProperty(IFRAME_ALLOWED_HOSTS_PROPERTY);
    IframeAllowedHosts allowedHosts = IFRAME_ALLOWED_HOSTS.get();
    if (!StringUtils.equals(value, allowedHosts.value())) {
      allowedHosts = new IframeAllowedHosts(value, parseAllowedIframeHosts(value));
      IFRAME_ALLOWED_HOSTS.set(allowedHosts);
    }
    return allowedHosts.hosts();
  }

  /**
   * @param src an iframe <code>src</code> value, entity-decoded
   * @return true when it is an https or protocol-relative URL whose host is exactly one of
   *         {@link #getAllowedIframeHosts()}, or a sub-domain of one of its
   *         <code>*.</code> entries
   */
  public static boolean isAllowedIframeSrc(String src) {
    if (StringUtils.isBlank(src)) {
      return false;
    }
    try {
      URI uri = new URI(encodeUriUnsafeChars(src.trim()));
      String scheme = uri.getScheme();
      String host = uri.getHost();
      return (scheme == null || scheme.equalsIgnoreCase("https"))
             && host != null
             && isAllowedIframeHost(host.toLowerCase(Locale.ROOT));
    } catch (Exception e) {
      return false;
    }
  }

  private static boolean isAllowedIframeHost(String host) {
    return getAllowedIframeHosts().stream()
                                  .anyMatch(allowedHost -> allowedHost.startsWith(WILDCARD_PREFIX) ? host.endsWith(allowedHost.substring(1))
                                                                                                   : host.equals(allowedHost));
  }

  private static String encodeUriUnsafeChars(String url) {
    StringBuilder encoded = new StringBuilder(url.length());
    for (byte b : url.getBytes(StandardCharsets.UTF_8)) {
      char c = (char) (b & 0xFF);
      if (c > 0x7F || URI_UNSAFE_CHARS.indexOf(c) >= 0) {
        encoded.append('%').append(String.format("%02X", b & 0xFF));
      } else {
        encoded.append(c);
      }
    }
    return encoded.toString();
  }

  private static void removeAttribute(List<String> attributes, String name) {
    for (int i = attributes.size() - 2; i >= 0; i -= 2) {
      if (name.equals(attributes.get(i))) {
        attributes.remove(i + 1);
        attributes.remove(i);
      }
    }
  }

  private static String getAttribute(List<String> attributes, String name) {
    for (int i = 0; i < attributes.size() - 1; i += 2) {
      if (name.equals(attributes.get(i))) {
        return attributes.get(i + 1);
      }
    }
    return null;
  }

  private static boolean hasAttribute(List<String> attributes, String name) {
    for (int i = 0; i < attributes.size(); i += 2) {
      if (name.equals(attributes.get(i))) {
        return true;
      }
    }
    return false;
  }

  static List<String> parseAllowedIframeHosts(String value) {
    if (value == null) {
      return DEFAULT_IFRAME_ALLOWED_HOSTS;
    }
    return Arrays.stream(value.split(","))
                 .map(host -> host.trim().toLowerCase(Locale.ROOT))
                 .filter(host -> !host.isEmpty())
                 .filter(host -> {
                   boolean valid = HOST_NAME.matcher(host).matches() || isWildcardHostName(host);
                   if (!valid) {
                     LOG.warn("Ignoring '{}' in {}: neither a host name nor a '*.' wildcard over two labels at least",
                              host,
                              IFRAME_ALLOWED_HOSTS_PROPERTY);
                   }
                   return valid;
                 })
                 .distinct()
                 .toList();
  }

  /**
   * @return true when the entry is <code>*.</code> followed by a domain of at least two
   *         labels, e.g. <code>*.sharepoint.com</code>
   */
  private static boolean isWildcardHostName(String host) {
    if (!host.startsWith(WILDCARD_PREFIX)) {
      return false;
    }
    String[] labels = host.substring(WILDCARD_PREFIX.length()).split("\\.", -1);
    return labels.length >= 2 && Arrays.stream(labels).allMatch(label -> HOST_LABEL.matcher(label).matches());
  }

  private static Predicate<String> matchesEither(final Pattern a, final Pattern b) {
    return s -> a.matcher(s).matches() || b.matcher(s).matches();
  }

  /** The property value and the host list parsed from it, replaced as a unit. */
  private record IframeAllowedHosts(String value, List<String> hosts) {
  }

}
