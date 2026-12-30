package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class ProductScoresTest {
    final ObjectMapper json=new ObjectMapper();
    JsonNode batch(String id,int orders,String share) {
        return json.valueToTree(Map.of("items",List.of(Map.of("product_info",Map.of("product_id",id),
                "order_count",orders,"order_share",share))));
    }
    @Test void verifiesLeadingPageAndKeepsMissingScoreUnknown() {
        var pages=new ArrayList<Integer>();
        var rows=ProductScores.read(1,p->{
            pages.add(p);
            return p==3?json.valueToTree(Map.of("items",List.of())):batch(""+p,3-p,"0.2");
        });
        assertEquals(List.of(1,2,3,1),pages);
        assertNull(rows.getFirst().get("score"));
        assertTrue(ProductScores.read(2,p->json.valueToTree(Map.of("status","NO_DATA"))).isEmpty());
    }
    @Test void refusesInconsistentSnapshots() {
        var empty=json.valueToTree(Map.of("items",List.of()));
        var pages=new ArrayDeque<>(List.of(batch("1",3,"1"),batch("2",1,"0"),empty,batch("1",4,"1")));
        assertThrows(ResponseStatusException.class,()->ProductScores.read(1,p->pages.remove()));
        assertTrue(pages.isEmpty());
        assertThrows(ResponseStatusException.class,()->ProductScores.read(1,p->batch("1",2,"0")));
        assertThrows(ResponseStatusException.class,()->ProductScores.read(1,p->batch(""+p,p,"0")));
        assertThrows(ResponseStatusException.class,()->ProductScores.read(2,p->batch("1",1,"1.01")));
        assertThrows(ResponseStatusException.class,()->ProductScores.read(2,p->json.createObjectNode()));
    }
}
