package com.github.thxmasj.backend.transport.inbox;

/// A valid message to dispatch to the process with the index
///
/// @param <M> the message
/// @param <T> the parsed body
public record Dispatch<M, T>(RoutedRequest<M, T> routedRequest, int process) {}
