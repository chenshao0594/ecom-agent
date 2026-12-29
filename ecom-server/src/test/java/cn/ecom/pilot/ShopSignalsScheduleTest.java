package cn.ecom.pilot;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import static cn.ecom.pilot.ShopAnalytics.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class ShopSignalsScheduleTest {
    @Autowired Store s;
    @Autowired PlatformSync sync;
    @Autowired PeriodReviews reviews;
    @Autowired TikTokShop client;
    @TempDir Path directory;
    final String tenant=Store.id(), conn=Store.id();
    final LocalDate day=LocalDate.now(ZoneOffset.UTC).minusDays(2);
    ShopAnalytics analytics;
    AnalyticsSchedules jobs;
    Path files;
    @BeforeEach void setup() throws Exception {
        analytics=new ShopAnalytics(s,sync,client,reviews,directory.toString());
        jobs=new AnalyticsSchedules(s,analytics);
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.create(s,tenant,tenant,"ADMIN");
        s.db.update("insert into membership(tenant,login,role) values(?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key,time_zone) values(?,'us','店铺','US','','UTC')",tenant);
        s.db.update("""
             insert into platform_connection(tenant,id,shop_id,source_mode,remote_id,owner_login,enabled,scheduled,start_date)
             values(?,?,'us','LIVE','seller',?,true,false,?)""",tenant,conn,tenant,day);
        files=Files.createDirectories(directory.resolve(tenant+"/us.signals/seller/REVIEWS"));
        jobs.toggle(tenant,"us",conn,Kind.REVIEWS,()->tenant,true,"EXPORT",null);
    }
    void write(LocalDate date,String id) throws Exception {
        Files.writeString(files.resolve(date+".csv"),ShopSignals.REVIEWS+"\nseller,"+date+",7001,"+id+",1,包装\n");
    }
    void run(LocalDate date) {
        s.db.update("update shop_analytics_schedule set target_day=?,next_at=current_timestamp(6) where tenant=?",date,tenant);
        jobs.tick();
    }
    Map<String,Object> status() {
        return s.one("select * from shop_analytics_schedule where tenant=?",tenant);
    }
    List<Integer> versions() {
        return s.db.queryForList("select revision from shop_analytics where tenant=? and begins=? order by revision",
                Integer.class,tenant,day);
    }
    @Test void missingFileWaitsThenLateRevisionsAreImportedOnce() throws Exception {
        run(day);
        assertThat(status()).containsEntry("state","WAITING").containsEntry("target_day",java.sql.Date.valueOf(day));
        assertThat(status().get("message").toString()).contains("一小时");
        assertThat(versions()).isEmpty();
        write(day,"R1");
        run(day);
        assertThat(status()).containsEntry("target_day",java.sql.Date.valueOf(day.plusDays(1)));
        assertThat(versions()).containsExactly(1);
        write(day,"R2");
        write(day.plusDays(1),"R3");
        run(day.plusDays(1));
        assertThat(versions()).containsExactly(1,2);
        assertThat(status()).containsEntry("target_day",java.sql.Date.valueOf(day.plusDays(2)));
        assertThat(s.one("select revision from shop_analytics where tenant=? and id=?",tenant,status().get("last_report")))
                .containsEntry("revision",1);
    }
    @Test void manualRevisionWinsOverRecheckAndChangedBindingStopsFutureReads() throws Exception {
        write(day,"R1");run(day);
        analytics.upload(tenant,"us",conn,Kind.REVIEWS,()->tenant,new Upload(day,ShopSignals.REVIEWS+"\nseller,"+day+",7001,manual,2,尺寸"));
        write(day,"R2");
        write(day.plusDays(1),"R3");
        run(day.plusDays(1));
        assertThat(versions()).containsExactly(1,2);
        s.db.update("update shop set time_zone='Europe/London' where tenant=?",tenant);
        run(day);
        assertThat(status()).containsEntry("state","PAUSED").containsEntry("next_at",null);
        assertThat(versions()).containsExactly(1,2);
    }
    @Test void explicitBackfillAndRetryKeepOneJobPerStoreDimension() throws Exception {
        jobs.toggle(tenant,"us",conn,Kind.REVIEWS,()->tenant,false,"",null);
        var old=LocalDate.now(ZoneOffset.UTC).minusDays(32);
        assertThatThrownBy(()->jobs.toggle(tenant,"us",conn,Kind.REVIEWS,()->tenant,true,"EXPORT",old))
                .hasMessageContaining("31");
        jobs.toggle(tenant,"us",conn,Kind.REVIEWS,()->tenant,true,"EXPORT",day);
        jobs.tick();
        assertThat(status()).containsEntry("target_day",java.sql.Date.valueOf(day));
        write(day,"R1");
        jobs.retry(tenant,"us",conn,Kind.REVIEWS,()->tenant);
        jobs.tick();
        assertThat(versions()).containsExactly(1);
        var oneOff=analytics.delivery(tenant,"us",conn,Kind.REVIEWS,tenant,day,current->{},null);
        assertThat(oneOff.get("id")).isEqualTo(status().get("last_report"));
        assertThat(versions()).containsExactly(1);
        assertThat(status()).containsEntry("target_day",java.sql.Date.valueOf(day.plusDays(1)));
    }
    @Test void malformedExportPausesWithoutReplacingGoodData() throws Exception {
        write(day,"R1");run(day);
        Files.writeString(files.resolve(day+".csv"),"not,a,valid,file");
        run(day);
        assertThat(status()).containsEntry("state","PAUSED").containsEntry("next_at",null);
        assertThat(status().get("message").toString()).contains("列名");
        assertThat(versions()).containsExactly(1);
    }
}
