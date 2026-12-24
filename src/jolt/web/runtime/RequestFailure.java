package jolt.web.runtime;

import jolt.web.HttpResponse;

/** A mistake of the client, with its answer. It has no stack trace, because the router catches it and nothing logs it. */
final class RequestFailure extends RuntimeException {
    private final HttpResponse<byte[]> response;

    RequestFailure(int status, String line) {
        super(null, null, false, false);
        this.response = HttpResponse.text(status, line + "\n");
    }

    HttpResponse<byte[]> response() { return response; }
}
