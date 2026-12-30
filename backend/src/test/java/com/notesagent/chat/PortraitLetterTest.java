package com.notesagent.chat;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.notesagent.chat.PortraitLetter.*;

class PortraitLetterTest {
    final UUID a = UUID.randomUUID(), b = UUID.randomUUID();
    @Test void staleAndWithdrawnEvidenceCannotBeReused() {
        var old = Map.of(a,"first",b,"second");
        assertFalse(reusable(old, Map.of(a,"first"), Set.of()));
        assertFalse(reusable(old, Map.of(a,"edited",b,"second"), Set.of()));
        var now = new HashMap<>(old);
        var next = UUID.randomUUID();
        now.put(next,"new");
        assertTrue(reusable(old, now, Set.of()));
        assertFalse(reusable(old, now, Set.of(next)));
        now.put(UUID.randomUUID(),"another");
        now.put(UUID.randomUUID(),"third");
        assertFalse(reusable(old, now, Set.of()));
    }

    @Test void requiresExistingDistinctReferencesForChallenges() {
        var ids = List.of(a,b);
        var observation = new Draft("observation","观察",List.of(1));
        for (var refs : List.of(List.of(1,1),List.of(1,3),List.of(0,1),List.of(2))) {
            assertThrows(IllegalArgumentException.class, () -> validate(
                    List.of(observation,new Draft("challenge","推断",refs)),ids));
        }
        assertEquals(ids, validate(List.of(observation,new Draft("challenge","推断",List.of(1,2))),ids).getLast().refs());
    }
}
