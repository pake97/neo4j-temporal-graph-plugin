package io.github.timeseries.neo4j;

import static org.junit.jupiter.api.Assertions.*;

import io.github.timeseries.neo4j.GameIndexResolver.GameRecord;
import java.util.List;
import org.junit.jupiter.api.Test;

class GameIndexResolverTest {

    static List<String> errors(GameRecord... games) {
        return GameIndexResolver.validate(List.of(games));
    }

    @Test
    void validContiguousAndEmpty() {
        assertEquals(List.of(), errors());
        assertEquals(List.of(), errors(new GameRecord("a", "G2", 1L), new GameRecord("b", "G1", 0L)));
    }

    @Test
    void malformedGames() {
        assertEquals(List.of("Game a is missing gameId"), errors(new GameRecord("a", null, 0L)));
        assertEquals(List.of("Game a is missing gameIndex"), errors(new GameRecord("a", "G1", null)));
        assertEquals(List.of("Game a has non-string gameId 7 (Long)"), errors(new GameRecord("a", 7L, 0L)));
        assertEquals(List.of("Game a has non-integer gameIndex 0.0 (Double)"), errors(new GameRecord("a", "G1", 0.0)));
        assertEquals(List.of("Game a has non-integer gameIndex '0' (String)"), errors(new GameRecord("a", "G1", "0")));
        assertEquals(List.of("Game a has negative gameIndex -1"), errors(new GameRecord("a", "G1", -1L)));
    }

    @Test
    void duplicatesAndGaps() {
        assertEquals(List.of("Duplicate gameId 'G1' on games a, b"),
                errors(new GameRecord("a", "G1", 0L), new GameRecord("b", "G1", 1L)));
        assertEquals(List.of("Duplicate gameIndex 0 on games a, b",
                        "Game indices are not contiguous: gameIndex 1 is missing (1 missing in 0..2)"),
                errors(new GameRecord("a", "G1", 0L), new GameRecord("b", "G2", 0L), new GameRecord("c", "G3", 2L)));
        assertEquals(List.of("Game indices are not contiguous: gameIndex 3 is missing (1 missing in 0..4)"),
                errors(new GameRecord("a", "G0", 0L), new GameRecord("b", "G1", 1L), new GameRecord("c", "G2", 2L),
                        new GameRecord("d", "G4", 4L)));
        assertEquals(List.of("Game indices are not contiguous: gameIndex 0 is missing (5 missing in 0..5)"),
                errors(new GameRecord("a", "G5", 5L)));
    }
}
