package com.github.thxmasj.backend.core;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption.Predefined;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/// Within this module the module system can't keep the layers apart, because every package can use every other one
/// (see Modules in docs/modules.md). These tests check the compiled classes instead, so that the concepts of a layer
/// below don't leak through the abstraction of the layer above, as written down in "Layers speak their own language"
/// in docs/principles.md: the state machine speaks of entity types, entities and events, and the storage layer
/// translates tables, keys and database errors into those, so nothing else in core may depend on the JDBC
/// implementation of the storage. The database modules do depend on it, through the qualified exports of
/// module-info.java; these rules check core's own classes.
public class ArchitectureTest {

  private static final String CORE = "com.github.thxmasj.backend.core";
  private static final String JDBC = "..internal.database.jdbc..";

  private static final JavaClasses CORE_CLASSES = importCoreClasses();

  private static JavaClasses importCoreClasses() {
    JavaClasses classes = new ClassFileImporter()
        .withImportOption(Predefined.DO_NOT_INCLUDE_TESTS)
        .importPackages(CORE);
    if (classes.stream().noneMatch(c -> c.getName().equals(StateMachine.class.getName()))) {
      throw new IllegalStateException("expected the compiled classes of the core module, imported " + classes.size());
    }
    return classes;
  }

  @Test
  public void jdbcClientIsUsedOnlyWithinItsOwnPackage() {
    ArchRule rule = noClasses().that().resideInAPackage(CORE + "..")
        .and().resideOutsideOfPackage(JDBC)
        .should().dependOnClassesThat().resideInAPackage(JDBC)
        .because("the JDBC client lies behind the storage interface, which speaks of entities and events, not of JDBC");
    rule.check(CORE_CLASSES);
  }

  @Test
  public void databaseInterfaceDoesNotDependOnInternals() {
    ArchRule rule = noClasses().that().resideInAPackage(CORE + ".database..")
        .should().dependOnClassesThat().resideInAPackage(CORE + ".internal..")
        .because("the database interface of core is independent of the storage behind it");
    rule.check(CORE_CLASSES);
  }
}
