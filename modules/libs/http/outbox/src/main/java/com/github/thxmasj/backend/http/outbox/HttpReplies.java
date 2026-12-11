package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.Masking;
import java.util.function.BiFunction;
import java.util.function.Function;

/// What the HTTP builders tell an outbox of the replies to its requests, the responses: how one is made valid, and
/// what is masked of the requests and responses stored
final class HttpReplies {

  private HttpReplies() {}

  /// The response with the payload the content parser makes of its body, or why it isn't valid
  ///
  /// @param contentParser             the parser of the body, if the request aware one is null
  /// @param requestAwareContentParser the parser of the body, given the request too, or null
  static <RQ, RS> BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<HttpResponse<RS>>> replyParser(
      Function<HttpResponse<byte[]>, Validated<RS>> contentParser,
      BiFunction<HttpRequest<RQ>, HttpResponse<byte[]>, Validated<RS>> requestAwareContentParser
  ) {
    return (request, response) -> {
      Validated<RS> payload = requestAwareContentParser != null ?
          requestAwareContentParser.apply(request, response) :
          contentParser.apply(response);
      return payload.isInvalid() ?
          Validated.invalid(payload.invalidReason()) :
          Validated.valid(new HttpResponse<>(
              response.statusCode(),
              response.reasonPhrase(),
              response.headers(),
              payload.validValue()
          ));
    };
  }

  /// The request as stored, masked as bytes. A body which can't be read as the payload once masked is stored as none.
  static <RQ> HttpRequest<RQ> maskedRequest(Masking masking, DataType<RQ> payloadType, HttpRequest<RQ> request) {
    if (!masking.appliesTo(request))
      return request;
    HttpRequest<byte[]> raw = request.map(body -> body != null ? payloadType.marshal(body) : null);
    return masking.mask(raw).map(body -> payload(payloadType, body));
  }

  /// The response as stored, masked as bytes. A body which can't be read as the payload once masked, e.g. a masked JSON
  /// body, is stored as none.
  static <RS> HttpResponse<RS> maskedResponse(Masking masking, DataType<RS> payloadType, HttpResponse<RS> response) {
    if (!masking.appliesTo(response))
      return response;
    HttpResponse<byte[]> raw = response.map(body -> body != null ? payloadType.marshal(body) : null);
    return masking.mask(raw).map(body -> payload(payloadType, body));
  }

  private static <P> P payload(DataType<P> payloadType, byte[] body) {
    if (body == null)
      return null;
    try {
      return payloadType.unmarshal(body);
    } catch (RuntimeException e) {
      return null;
    }
  }

}
