package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class ListingInventoryTest {
    @Test void sharedPoolsCountOnceAndConflictingBalancesRequireReview() {
        var inventory=new ListingInventory.Inventory();
        Instant now=Instant.now();
        assertNull(inventory.total());
        inventory.include("shared",240,"DEMO",now,now);
        inventory.include("shared",240,"DEMO",now,now);
        inventory.include("US",16,"DEMO",now,now);
        inventory.include("GB",16,"DEMO",now,now);
        assertEquals(272L,inventory.total());
        inventory.include("shared",239,"DEMO",now,now);
        assertNull(inventory.total());
    }
    @Test void staleAndMixedSourcesCannotBeTotalled() {
        Instant now=Instant.now();
        var stale=new ListingInventory.Inventory();
        stale.include("US",1,"LIVE",now.minusSeconds(86401),now);
        assertNull(stale.total());
        var mixed=new ListingInventory.Inventory();
        mixed.include("US",0,"LIVE",now,now);
        assertEquals(0L,mixed.total());
        mixed.include("GB",1,"DEMO",now,now);
        assertNull(mixed.total());
    }
}
