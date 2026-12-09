package com.github.thxmasj.backend.core;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

/// Checks the rules of [Modules](https://the-backend-project.github.io/backend/modules/)
/// that the module system can't check, because they are about the packages within core. Between modules, the exports of
/// `module-info.java` check them.
class ArchitectureTest {

  private static final String CORE = "com.github.thxmasj.backend.core";
  private static final JavaClasses classes = importCore();

  private static JavaClasses importCore() {
    // The classes of core itself, without its tests, from the directory or jar they were loaded from
    Path location;
    try {
      location = Path.of(StateMachine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
    JavaClasses imported;
    if (Files.isDirectory(location))
      imported = new ClassFileImporter().importPath(location);
    else try (var jar = new JarFile(location.toFile())) {
      imported = new ClassFileImporter().importJar(jar);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    if (!imported.contain(StateMachine.class))
      throw new IllegalStateException("The classes of core were not found in " + location);
    return imported;
  }

  /// The JDBC client is shared with the database modules of the JDBC drivers, through the qualified export in
  /// `module-info.java`. The rest of core reaches the databases through `core.database` and the storage interface.
  @Test
  void nothingElseInCoreDependsOnTheJdbcClient() {
    noClasses()
        .that().resideOutsideOfPackage(CORE + ".internal.database.jdbc..")
        .should().dependOnClassesThat().resideInAPackage(CORE + ".internal.database.jdbc..")
        .check(classes);
  }

  /// `core.database` is exported to applications, so it doesn't depend on core's internals.
  @Test
  void theDatabaseApiDoesNotDependOnInternals() {
    noClasses()
        .that().resideInAPackage(CORE + ".database..")
        .should().dependOnClassesThat().resideInAPackage(CORE + ".internal..")
        .check(classes);
  }

  /// The storage layer serves the state machine in terms of entities and events, and doesn't depend on the state
  /// machine that uses it.
  @Test
  void theStorageDoesNotDependOnTheStateMachine() {
    noClasses()
        .that().resideInAPackage(CORE + ".internal.database..")
        .should().dependOnClassesThat(belongToAnyOf(StateMachine.class, TransitionModelBuilder.class))
        .check(classes);
  }

}
