package vn.ah;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.*;
import org.sqlite.SQLiteDataSource;
import java.util.*;
import java.util.concurrent.*;
import static vn.ah.Market.*;
import static org.junit.jupiter.api.Assertions.*;

class MarketTest {
    Market db;
    long now=1_800_000_000_000L;
    UUID seller=UUID.randomUUID(), buyer=UUID.randomUUID();
    @BeforeEach void open() throws Exception {
        var cfg=new HikariConfig();var source=new SQLiteDataSource();source.setUrl("jdbc:sqlite::memory:");
        cfg.setDataSource(source);cfg.setMaximumPoolSize(1);db=new Market(cfg,false,()->now);
    }
    @AfterEach void close(){db.close();}
    Lot lot(long price){return new Lot(UUID.randomUUID(),seller,"Steve",price,"blue shulker box",new byte[]{12,34,-1});}
    @Test void searchAndLimits() throws Exception {
        var a=lot(400);var b=lot(100);
        assertTrue(db.stage(a,2));assertTrue(db.list(buyer,Page.HOME).isEmpty());
        assertTrue(db.stage(b,2));assertFalse(db.stage(lot(200),2));
        for(var l:List.of(a,b)) db.transition(l.id(),"STAGED","LIVE");
        var result=db.list(buyer,Page.HOME.search("BLUE_SHULKER").cycle());
        assertEquals(2,result.size());assertEquals(b.id(),result.getFirst().id());
        assertTrue(db.list(buyer,new Page(true,"",Sort.NEW,0)).isEmpty());
        assertFalse(db.reserve(a,buyer,true));assertFalse(db.reserve(a,seller,false));
        assertTrue(db.reserve(a,seller,true));assertTrue(db.stage(lot(500),2));
        assertNull(db.claim(buyer,a.id()));assertArrayEquals(a.item(),db.claim(seller,a.id()).item());
    }
    @Test void concurrentBuyersAndRefund() throws Exception {
        var a=lot(100);db.stage(a,1);db.transition(a.id(),"STAGED","LIVE");
        try(var threads=Executors.newFixedThreadPool(8)) {
            var results=threads.invokeAll(Collections.nCopies(40,(Callable<Boolean>)()->db.reserve(a,UUID.randomUUID(),false)));
            int success=0;for(var result:results) if(result.get()) success++;
            assertEquals(1,success);
        }
        db.transition(a.id(),"PAYING","LIVE");assertTrue(db.reserve(a,buyer,false));
        db.transition(a.id(),"PAYING","READY");assertNotNull(db.claim(buyer,null));assertNull(db.claim(buyer,null));
        db.transition(a.id(),"GIVING","READY");assertNotNull(db.claim(buyer,null));
        db.transition(a.id(),"GIVING",null);assertNull(db.claim(buyer,null));
    }
    @Test void expiryAndRetention() throws Exception {
        var a=lot(100);var b=lot(200);
        for(var l:List.of(a,b)){assertTrue(db.stage(l,2));db.transition(l.id(),"STAGED","LIVE");}
        now+=java.time.Duration.ofDays(7).toMillis()-1;
        assertEquals(2,db.list(buyer,Page.HOME).size());assertTrue(db.list(seller,Page.EXPIRED).isEmpty());
        now++;
        assertTrue(db.list(buyer,Page.HOME).isEmpty());assertFalse(db.reserve(a,buyer,false));
        assertTrue(db.list(buyer,Page.EXPIRED).isEmpty());assertEquals(2,db.list(seller,Page.EXPIRED).size());
        assertTrue(db.stage(lot(300),1));
        now+=java.time.Duration.ofDays(14).toMillis()-1;
        assertEquals(0,db.purge());assertTrue(db.reserve(a,seller,true));
        now++;
        assertFalse(db.reserve(b,seller,true));assertEquals(a.id(),db.list(seller,Page.EXPIRED).getFirst().id());
        assertEquals(1,db.purge());assertNotNull(db.claim(seller,a.id()));
    }
    @Test void inboxPagesArePrivateAndClaimSelectedLot() throws Exception {
        for(int i=1;i<=46;i++) {
            var entry=lot(i);assertTrue(db.stage(entry,1));db.transition(entry.id(),"STAGED","LIVE");
            assertTrue(db.reserve(entry,buyer,false));db.transition(entry.id(),"PAYING","READY");
        }
        var page=Page.EXPIRED.cycle().at(1);
        assertTrue(db.list(seller,Page.EXPIRED).isEmpty());
        var tail=db.list(buyer,page);assertEquals(1,tail.size());
        var selected=tail.getFirst();assertTrue(selected.ready());assertEquals(46,selected.price());
        assertNull(db.claim(seller,selected.id()));assertEquals(selected.id(),db.claim(buyer,selected.id()).id());
        assertTrue(db.list(buyer,page).isEmpty());assertEquals(45,db.list(buyer,Page.EXPIRED).size());
    }
    @Test void protocolAndPrice(){
        assertFalse(dialogs(770));assertTrue(dialogs(771));assertTrue(dialogs(772));
        assertEquals(150000,parse("1.5k"));assertEquals(1,parse("0.01"));
        for(String raw:List.of("NaN","-1","0","1.001","40.01T","1e3")) assertEquals(-1,parse(raw));
    }
}
