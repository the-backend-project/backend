module com.github.thxmasj.backend.helloworld {
  // The greetings answer the requests that create them on the requests of the inbox
  requires transitive com.github.thxmasj.backend.http.inbox;

  // Exported to every module, as the template of card payments is: any API or process of the application may be built
  // on the domain, and Jackson reads the data of its events
  exports com.github.thxmasj.backend.helloworld;
}
