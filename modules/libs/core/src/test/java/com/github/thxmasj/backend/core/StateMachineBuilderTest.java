package com.github.thxmasj.backend.core;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

public class StateMachineBuilderTest {

  /// Refused, as a constant not created yet would be
  private static final List<EntityType> refused = Arrays.asList((EntityType) null);

  @Test
  public void clientIsClosedWhenTheStateMachineCantBeBuilt() throws Exception {
    var client = mock(DatabaseClient.class);
    var builder = StateMachine.builder(refused, mock(Database.class), client, "Schema");
    assertThatThrownBy(builder::build).isInstanceOf(NullPointerException.class);
    verify(client).close();
  }

  @Test
  public void builderBuildsOneStateMachineOnly() {
    var builder = StateMachine.builder(refused, mock(Database.class), mock(DatabaseClient.class), "Schema");
    assertThatThrownBy(builder::build).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("built a state machine already");
  }

  @Test
  public void clientIsClosedWhenTheDatabaseIsMissing() throws Exception {
    var client = mock(DatabaseClient.class);
    assertThatThrownBy(() -> StateMachine.builder(List.of(), null, client, "Schema"))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("database");
    verify(client).close();
  }

  @Test
  public void missingClientIsRefusedWhenGiven() {
    assertThatThrownBy(() -> StateMachine.builder(List.of(), mock(Database.class), null, "Schema"))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("client");
  }

}
