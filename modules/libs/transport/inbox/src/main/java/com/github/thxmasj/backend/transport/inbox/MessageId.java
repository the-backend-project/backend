package com.github.thxmasj.backend.transport.inbox;

/// The id of a message, by which a repeated message is recognised. Its client id tells apart the ids of different
/// clients, and its value is the id the client gives the message.
public record MessageId(String clientId, String value) {}
