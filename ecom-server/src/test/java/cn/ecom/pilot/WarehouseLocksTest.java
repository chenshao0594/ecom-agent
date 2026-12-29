package cn.ecom.pilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WarehouseLocksTest {
    @Test void recoveryReadsOnlyAndRejectsMismatchedReceipt() throws Exception {
        var json=new ObjectMapper();
        var gateway=new WarehouseLocks(new Store(null,json,new TransactionTemplate(),null),null);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var requests=new CopyOnWriteArrayList<String>();
        var units=new AtomicInteger(4);
        server.createContext("/v1/inventory-locks/hold",exchange->{
            requests.add(exchange.getRequestMethod());
            var bytes=json.writeValueAsBytes(Map.of("request_id","verified-1","code",0,"data",Map.of(
                    "accountId","demo","orderId","hold","operationId","hold-LOCKED","sku","A",
                    "pool","shared","units",units.get(),"status","LOCKED")));
            exchange.sendResponseHeaders(200,bytes.length);
            try (var stream=exchange.getResponseBody()) { stream.write(bytes); }
        });
        server.start();
        try {
            var profile=new ErpOrders.Profile("demo","http://127.0.0.1:"+server.getAddress().getPort(),"token","demo");
            var command=new WarehouseLocks.Command("hold","A","shared",4,true,profile);
            assertEquals("verified-1",gateway.reconcile(command,true).reference());
            units.set(5);
            assertThrows(ResponseStatusException.class,()->gateway.reconcile(command,true));
            assertEquals(List.of("GET","GET"),requests);
        } finally { server.stop(0); }
    }
}
