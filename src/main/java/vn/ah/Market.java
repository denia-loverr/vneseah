package vn.ah;

import com.zaxxer.hikari.*;
import java.math.BigDecimal;
import java.sql.*;
import java.util.*;

final class Market implements AutoCloseable {
    static final long SALE=java.time.Duration.ofDays(7).toMillis(), DELETE=SALE+java.time.Duration.ofDays(14).toMillis();
    private final java.util.function.LongSupplier clock;
    record Lot(UUID id, UUID seller, String name, long price, String search, byte[] item,long created,boolean ready) {
        Lot(UUID id,UUID seller,String name,long price,String search,byte[] item){this(id,seller,name,price,search,item,0,false);}
    }
    enum Sort { NEW, LOW, HIGH }
    record Page(boolean mine, String query, Sort sort, int index,boolean expired) {
        Page(boolean mine,String query,Sort sort,int index){this(mine,query,sort,index,false);}
        static final Page EXPIRED=new Page(true,"",Sort.NEW,0,true);
        static final Page HOME = new Page(false,"",Sort.NEW,0);
        Page at(int n) { return new Page(mine,query,sort,Math.max(0,n),expired); }
        Page search(String text) { return new Page(mine,text,sort,0,expired); }
        Page cycle() { return new Page(mine,query,Sort.values()[(sort.ordinal()+1)%3],0,expired); }
    }
    static boolean dialogs(int protocol) { return protocol>=771; }
    static long parse(String raw) {
        if (!raw.matches("[0-9]{1,14}(\\.[0-9]{1,2})?[kKmMbBtT]?")) return -1;
        int tier="KMBT".indexOf(Character.toUpperCase(raw.charAt(raw.length()-1)))+1;
        var n=new BigDecimal(tier==0?raw:raw.substring(0,raw.length()-1)).movePointRight(2+3*tier);
        return n.signum()>0 && n.compareTo(BigDecimal.valueOf(4_000_000_000_000_000L))<=0?n.longValueExact():-1;
    }
    static String money(long cents) { return BigDecimal.valueOf(cents,2).stripTrailingZeros().toPlainString(); }
    private final HikariDataSource pool;
    private final boolean mysql;
    Market(HikariConfig cfg,boolean mysql) throws SQLException {
        this(cfg,mysql,System::currentTimeMillis);
    }
    Market(HikariConfig cfg,boolean mysql,java.util.function.LongSupplier clock) throws SQLException {
        this.clock=clock;
        this.mysql=mysql;
        pool=new HikariDataSource(cfg);
        try(var c=pool.getConnection();var s=c.createStatement()) {
            String engine=mysql?" ENGINE=InnoDB":"";
            s.execute("CREATE TABLE IF NOT EXISTS ah_owners (seller CHAR(36) PRIMARY KEY)"+engine);
            s.execute("CREATE TABLE IF NOT EXISTS ah_lots (id CHAR(36) PRIMARY KEY, seller CHAR(36) NOT NULL, seller_name VARCHAR(64) NOT NULL, price BIGINT NOT NULL, keywords TEXT NOT NULL, item LONGBLOB NOT NULL, created BIGINT NOT NULL, phase VARCHAR(16) NOT NULL, recipient CHAR(36))"+engine);
        } catch(SQLException e) { close(); throw e; }
    }
    private static int update(Connection c,String sql,Object... args) throws SQLException {
        try(var s=c.prepareStatement(sql)) {
            for(int i=0;i<args.length;i++) s.setObject(i+1,args[i] instanceof UUID ? args[i].toString():args[i]);
            return s.executeUpdate();
        }
    }
    boolean stage(Lot lot,int limit) throws SQLException {
        try(var c=pool.getConnection()) {
            c.setAutoCommit(false);
            try {
                // Serialize quota checks by seller, even when multiple servers share MySQL.
                update(c,"INSERT INTO ah_owners(seller) VALUES (?) "+(mysql?"ON DUPLICATE KEY UPDATE seller=seller":"ON CONFLICT(seller) DO NOTHING"),lot.seller);
                try(var q=c.prepareStatement("SELECT COUNT(*) FROM ah_lots WHERE seller=? AND (phase IN ('STAGED','PAYING') OR (phase='LIVE' AND created>?))")) {
                    q.setString(1,lot.seller.toString());
                    q.setLong(2,clock.getAsLong()-SALE);
                    try(var r=q.executeQuery()) { r.next(); if(r.getLong(1)>=limit) { c.rollback();return false; } }
                }
                update(c,"INSERT INTO ah_lots(id,seller,seller_name,price,keywords,item,created,phase) VALUES(?,?,?,?,?,?,?,'STAGED')",lot.id,lot.seller,lot.name,lot.price,lot.search,lot.item,clock.getAsLong());
                c.commit();return true;
            } catch(SQLException e) { c.rollback();throw e; }
        }
    }
    private Lot read(ResultSet r) throws SQLException {
        return new Lot(UUID.fromString(r.getString("id")),UUID.fromString(r.getString("seller")),r.getString("seller_name"),r.getLong("price"),r.getString("keywords"),r.getBytes("item"),r.getLong("created"),"READY".equals(r.getString("phase")));
    }
    int purge() throws SQLException {
        try(var c=pool.getConnection()){return update(c,"DELETE FROM ah_lots WHERE phase='LIVE' AND created<=?",clock.getAsLong()-DELETE);}
    }
    List<Lot> list(UUID owner,Page page) throws SQLException {
        String order=switch(page.sort) { case NEW -> "created DESC"; case HIGH -> "price DESC"; case LOW -> "price ASC"; };
        String range=page.expired?"((phase='LIVE' AND created<=? AND created>? AND seller=?) OR (phase='READY' AND recipient=?)) ":"phase='LIVE' AND created>? "+(page.mine?"AND seller=? ":"");
        String sql="SELECT * FROM ah_lots WHERE instr(keywords,?)>0 AND "+range+"ORDER BY "+order+",id LIMIT 46 OFFSET ?";
        try(var c=pool.getConnection();var s=c.prepareStatement(sql)) {
            s.setString(1,page.query.toLowerCase(Locale.ROOT).replace('_',' '));
            long now=clock.getAsLong();int pos=2;
            s.setLong(pos++,now-SALE);
            if(page.expired) s.setLong(pos++,now-DELETE);
            if(page.mine||page.expired) s.setString(pos++,owner.toString());
            if(page.expired) s.setString(pos++,owner.toString());
            s.setLong(pos,45L*page.index);
            List<Lot> result=new ArrayList<>();
            try(var r=s.executeQuery()) { while(r.next()) result.add(read(r)); }
            return result;
        }
    }
    boolean reserve(Lot lot,UUID actor,boolean takeBack) throws SQLException {
        if(lot.seller.equals(actor)!=takeBack) return false;
        try(var c=pool.getConnection()) {
            return update(c,"UPDATE ah_lots SET phase=?,recipient=? WHERE id=? AND seller=? AND price=? AND phase='LIVE' AND created>?",takeBack?"READY":"PAYING",actor,lot.id,lot.seller,lot.price,clock.getAsLong()-(takeBack?DELETE:SALE))==1;
        }
    }
    void transition(UUID id,String from,String to) throws SQLException {
        try(var c=pool.getConnection()) {
            int changed=to==null?update(c,"DELETE FROM ah_lots WHERE id=? AND phase=?",id,from):
                update(c,"UPDATE ah_lots SET phase=?"+(to.equals("LIVE")?",recipient=NULL":"")+" WHERE id=? AND phase=?",to,id,from);
            if(changed!=1) throw new SQLException("Trạng thái giao dịch không khớp: "+id);
        }
    }
    Lot claim(UUID player, UUID id) throws SQLException {
        try(var c=pool.getConnection();var q=c.prepareStatement("SELECT * FROM ah_lots WHERE recipient=? AND phase='READY' "+(id==null?"":"AND id=? ")+"ORDER BY created LIMIT 1")) {
            q.setString(1,player.toString()); if(id!=null) q.setString(2,id.toString());
            Lot lot;
            try(var r=q.executeQuery()) { if(!r.next()) return null; lot=read(r); }
            return update(c,"UPDATE ah_lots SET phase='GIVING' WHERE phase='READY' AND id=? AND recipient=?",lot.id,player)==1?lot:null;
        }
    }
    public void close(){ pool.close(); }
}
