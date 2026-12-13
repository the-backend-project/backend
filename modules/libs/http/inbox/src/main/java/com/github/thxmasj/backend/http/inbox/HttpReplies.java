package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.transport.inbox.Replies;
import java.time.ZonedDateTime;

/// The HTTP responses of the inbox requests: a problem detail with the status code of each kind of reply, or of the
/// refusal of the authorizer, with its challenge
final class HttpReplies implements Replies<HttpResponse<byte[]>, Refused> {

  /// The detail of the response to a retry whose first response has something masked
  private static final String UNREPEATABLE = "The response of the first request can't be repeated, as it is masked";

  @Override
  public HttpResponse<byte[]> reply(Kind kind, String detail, EventReference reference, String correlationId, ZonedDateTime timestamp) {
    HttpResponseCreator creator = switch (kind) {
      case Accepted -> new Created();
      case Invalid -> new BadRequest();
      case Rejected -> new UnprocessableEntity();
      case Failed -> new InternalServerError();
      case Unrepeatable -> new Conflict();
    };
    String data = kind == Kind.Unrepeatable ? UNREPEATABLE : detail;
    return creator.create(data, reference != null ? reference.entityId() : null, timestamp, correlationId);
  }

  @Override
  public HttpResponse<byte[]> refused(Refused refused, String correlationId, ZonedDateTime timestamp) {
    String reasonPhrase = switch (refused.statusCode()) {
      case 400 -> "Bad Request";
      case 401 -> "Unauthorized";
      case 403 -> "Forbidden";
      default -> "Refused";
    };
    var creator = new HttpResponseCreator(refused.statusCode(), reasonPhrase) {
      @Override
      protected Headers headers(String correlationId, String data) {
        if (refused.challenge() == null)
          return super.headers(correlationId, data);
        return super.headers(correlationId, data).plus("WWW-Authenticate", refused.challenge());
      }
    };
    return creator.create(refused.reason(), null, timestamp, correlationId);
  }
}
