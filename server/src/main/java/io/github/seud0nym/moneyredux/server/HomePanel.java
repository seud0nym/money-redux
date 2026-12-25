package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiRequired;

/**
 * One Home page panel in a user's {@link UserSettings#homePanels()}. The list's order is the order
 * of the panels.
 *
 * @param id the web page's name for the panel: a to z, 0 to 9 and hyphens, starting with a letter
 */
public record HomePanel(@OpenApiRequired String id, boolean collapsed, boolean hidden) {}
