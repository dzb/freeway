package com.jujin.freeway.http;

import java.util.Objects;

/**
 * One response: the final head plus the body source. The support object plans
 * it; the transport executes it. {@code gzip} is the support object's explicit
 * transport instruction; a handler-supplied {@code Content-Encoding} header is
 * not a request for the transport to compress an already-encoded body.
 *
 * @param head  final response head
 * @param body  source of the response body
 * @param gzip  true when the transport must gzip the body before framing it
 */
public record ResponsePlan(ResponseHead head, ResponseBody body, boolean gzip) {

    public ResponsePlan {
        Objects.requireNonNull(head, "head");
        Objects.requireNonNull(body, "body");
    }
}
