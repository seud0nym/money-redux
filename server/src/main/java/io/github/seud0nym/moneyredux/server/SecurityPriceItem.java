package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.javalin.openapi.OpenApiPropertyType;
import io.javalin.openapi.OpenApiRequired;

/**
 * A security's price for one day.
 *
 * @param priceE10 price x 10^10, in the security's currency
 * @param source {@code manual}, {@code import}, {@code transaction} or {@code download}
 */
public record SecurityPriceItem(
    String securityUid,
    String asOf,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiRequired
        long priceE10,
    String source) {}
