package com.notesagent.chat;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.notesagent.chat.DimensionInsight.*;

class DimensionInsightTest {
    final LocalDate day = LocalDate.of(2026,1,1);
    final List<UUID> ids = List.of(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
    final List<Source> rows = List.of(new Source(1,day,"user_confirmed",List.of(1),"先确认"),
            new Source(2,day,"user_confirmed",List.of(2),"直接做"),
            new Source(3,day.plusDays(2),"note_observation",List.of(1,3),"再确认"));
    final Draft core = new Draft("core","决策条件","看风险",List.of(1),List.of(2),"紧急时例外");

    @Test void counterexamplesRemainSeparate() {
        var result = validate(List.of(core),rows,ids).getFirst();
        assertEquals(List.of(ids.getFirst()),result.support());
        assertEquals(List.of(ids.get(1)),result.counter());
    }
    @Test void invalidOrOverlappingReferencesRejected() {
        for (var refs : List.of(List.of(1),List.of(2,2),List.of(4),List.of(0)))
            assertThrows(IllegalArgumentException.class,()->validate(List.of(
                    new Draft("core","标题","正文",List.of(1),refs,"边界")),rows,ids));
    }
    @Test void sharedOriginsCannotSupportPatternsAndSameDayCannotProveChange() {
        var pattern = new Draft("pattern","标题","正文",List.of(1,3),List.of(),"边界");
        var change = new Draft("change","标题","正文",List.of(1,2),List.of(),"边界");
        assertEquals(1,validate(List.of(core,pattern,change),rows,ids).size());
        assertTrue(independent(rows.subList(1,3),true));
    }
    @Test void insufficientMaterialCanStayBlank() {
        assertTrue(validate(List.of(),rows,ids).isEmpty());
        assertFalse(independent(List.of(rows.getFirst()),false));
    }
}
