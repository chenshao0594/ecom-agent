package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.Map;
import static cn.ecom.pilot.ActionGateway.field;
import static cn.ecom.pilot.ShopAnalytics.*;
import static cn.ecom.pilot.Store.conflict;

/** TikTok Shop LIVE list (202609). Only a seller's own official account exposes room IDs. */
final class LiveSession {
    private LiveSession() {}

    static void read(JsonNode item,Kind kind,Map<String,Object> row) {
        readTimes(field(item,"start_time"),field(item,"end_time"),row);
        if (kind==Kind.LIVES) row.put("id",key(item,"id"));
        else {
            // Never persist a third-party room ID or creator identifier. Ambiguous keys are
            // rejected by the same cross-page duplicate check as official sessions.
            String creator=item.path("creator").path("open_id").asText("");
            String source=kind.liveAccount+"|"+creator+"|"+row.get("start");
            row.put("id","local-"+TikTokShop.digest(source).substring(0,24));
        }
        if (kind!=Kind.LIVE_AFFILIATE) {
            JsonNode interaction=item.path("interaction_performance");
            row.put("likes",count(interaction,"likes"));
            row.put("comments",count(interaction,"comments"));
        }
    }

    private static void readTimes(String from,String to,Map<String,Object> row) {
        if (from.matches("[0-9]{1,11}") && to.matches("[0-9]{1,11}")) {
            long start=Long.parseLong(from),end=Long.parseLong(to);
            if (start==0 || end<start) throw conflict("直播场次时间异常");
            row.put("start",start);row.put("end",end);
            return;
        }
        // The Partner Center example also uses unzoned date-times. Keep the platform's
        // wall clock intact rather than converting it through the application server zone.
        try {
            var start=LocalDateTime.parse(from.replace(' ','T'));
            var end=LocalDateTime.parse(to.replace(' ','T'));
            if (end.isBefore(start)) throw conflict("直播场次时间异常");
            row.put("start",from);row.put("end",to);
        } catch (DateTimeException e) { throw conflict("直播场次时间异常"); }
    }
}
