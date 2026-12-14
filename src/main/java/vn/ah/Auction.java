package vn.ah;

import com.zaxxer.hikari.HikariConfig;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import static vn.ah.Market.*;

public final class Auction extends JavaPlugin {
    private final ExecutorService worker=Executors.newSingleThreadExecutor(Thread.ofPlatform().name("vneseah-db").factory());
    private final Set<UUID> busy=ConcurrentHashMap.newKeySet();
    private YamlConfiguration messages,sounds;
    private Menu menu;
    Market market;

    private YamlConfiguration load(String file) throws Exception {
        var f=new File(getDataFolder(),file);
        if(!f.exists()) saveResource(file,false);
        var y=new YamlConfiguration(); y.load(f); return y;
    }
    @Override public void onEnable() {
        try {
            saveDefaultConfig(); messages=load("messages.yml"); sounds=load("sounds.yml");
            if(!sounds.contains("gui-click")) {
                sounds.set("gui-click","ui.button.click");
                sounds.save(new File(getDataFolder(),"sounds.yml"));
            }
            var db=load("database.yml"); var cfg=new HikariConfig(); cfg.setConnectionTimeout(5000);
            boolean mysql=switch(db.getString("type","").toLowerCase(Locale.ROOT)) {
                case "sqlite" -> false; case "mysql" -> true;
                default -> throw new IllegalArgumentException("Chỉ hỗ trợ sqlite hoặc mysql");
            };
            if(mysql) {
                var ds=new com.mysql.cj.jdbc.MysqlDataSource();
                ds.setServerName(db.getString("mysql.host")); ds.setPort(db.getInt("mysql.port"));
                ds.setDatabaseName(db.getString("mysql.database")); cfg.setDataSource(ds);
                cfg.setUsername(db.getString("mysql.username"));cfg.setPassword(db.getString("mysql.password"));
                cfg.setMaximumPoolSize(db.getInt("mysql.pool-size",4));
            } else {
                var ds=new org.sqlite.SQLiteDataSource();
                ds.setUrl("jdbc:sqlite:"+new File(getDataFolder(),"auction.db").getAbsolutePath());
                cfg.setDataSource(ds);cfg.setMaximumPoolSize(1);
            }
            market=new Market(cfg,mysql);menu=new Menu(this);
            Runnable cleanup=()->{
                try { market.purge(); }
                catch(java.sql.SQLException ex) { getLogger().log(Level.WARNING,"Không dọn được kho hết hạn",ex); }
            };
            worker.execute(cleanup);
            Bukkit.getAsyncScheduler().runAtFixedRate(this,t->worker.execute(cleanup),1,1,TimeUnit.MINUTES);
            Bukkit.getPluginManager().registerEvents(menu,this);
        } catch(Exception ex) {
            getLogger().log(Level.SEVERE,"Không thể mở chợ",ex);Bukkit.getPluginManager().disablePlugin(this);
        }
    }
    @Override public void onDisable() {
        if(menu!=null) menu.shutdown();
        worker.shutdown();
        try { if(!worker.awaitTermination(8,TimeUnit.SECONDS)) worker.shutdownNow(); }
        catch(InterruptedException ex) { Thread.currentThread().interrupt(); worker.shutdownNow(); }
        if(market!=null) market.close();
    }
    void clickSound(Player p) {
        String sound=sounds.getString("gui-click","");
        if(!sound.isBlank()) p.playSound(p.getLocation(),sound,0.5f,1f);
    }
    void tell(Player p,String key,long price) {
        var msg=LegacyComponentSerializer.legacyAmpersand().deserialize(messages.getString(key,"&cLỗi cấu hình.").replace("<price>",money(price)));
        p.sendMessage(msg);p.sendActionBar(msg);
        String sound=sounds.getString(key,"");if(!sound.isBlank()) p.playSound(p.getLocation(),sound,0.6f,1);
    }
    interface Job { void run() throws Exception; }
    void async(Player p,UUID lot,Job job) {
        worker.execute(()->{
            try {job.run();}
            catch(Exception ex) {
                getLogger().log(Level.SEVERE,"Kiểm tra giao dịch "+lot+" của "+p.getUniqueId(),ex);
                if(lot!=null) busy.remove(p.getUniqueId());
                later(p,()->tell(p,"error",0),null);
            }
        });
    }
    void later(Player p,Runnable run,Runnable retired) {
        if(!isEnabled()) return;
        if(p.getScheduler().run(this,t->run.run(),retired)==null && retired!=null) retired.run();
    }
    private boolean allowed(Player p) { return p.getGameMode()!=GameMode.CREATIVE && p.getGameMode()!=GameMode.SPECTATOR; }
    private boolean begin(Player p) {
        if(!allowed(p)) {tell(p,"creative",0);return false;}
        if(!busy.add(p.getUniqueId())) {tell(p,"busy",0);return false;}
        return true;
    }
    private void done(Player p,String key,long price) {
        busy.remove(p.getUniqueId());later(p,()->tell(p,key,price),null);
    }
    int limit(Player p) {
        if(p.hasPermission("vneseah.limit.unlimited")) return Integer.MAX_VALUE;
        return p.getEffectivePermissions().stream().filter(i->i.getValue()).map(i->i.getPermission())
            .filter(s->s.matches("vneseah\\.limit\\.[0-9]{1,9}")).mapToInt(s->Integer.parseInt(s.substring(s.lastIndexOf('.')+1)))
            .max().orElse(Math.max(0,getConfig().getInt("default-limit",5)));
    }
    void list(Player p,ItemStack stack,long price) {
        if(!p.hasPermission("vneseah.sell")) {tell(p,"denied",0);return;}
        if(!begin(p)) return;
        UUID seller=p.getUniqueId();int maximum=limit(p);
        String keywords=(stack.getType().name()+" "+PlainTextComponentSerializer.plainText().serialize(stack.effectiveName())).toLowerCase(Locale.ROOT).replace('_',' ');
        Lot lot=new Lot(UUID.randomUUID(),seller,p.getName(),price,keywords,stack.serializeAsBytes());
        Runnable abandon=()->async(p,lot.id(),()->{market.transition(lot.id(),"STAGED",null);done(p,"changed",0);});
        async(p,lot.id(),()->{
            if(!market.stage(lot,maximum)) {done(p,"limit",0);return;}
            later(p,()->{
                var inv=p.getInventory();
                if(!allowed(p)||!p.hasPermission("vneseah.sell")||!stack.equals(inv.getItemInMainHand())) {abandon.run();return;}
                inv.setItemInMainHand(null);
                async(p,lot.id(),()->{market.transition(lot.id(),"STAGED","LIVE");done(p,"listed",price);});
            },abandon);
        });
    }
    void purchase(Player p,Lot lot,boolean takeBack) {
        if(p.getInventory().firstEmpty()<0) {tell(p,"full",0);return;}
        if(!begin(p)) return;
        UUID buyer=p.getUniqueId();
        Economy economy=Bukkit.getServicesManager().load(Economy.class);
        if(!takeBack && (economy==null || !economy.isEnabled())) {done(p,"error",0);return;}
        async(p,lot.id(),()->{
            if(!market.reserve(lot,buyer,takeBack)) {done(p,"missing",0);return;}
            if(!takeBack) {
                Runnable cancel=()->async(p,lot.id(),()->{market.transition(lot.id(),"PAYING","LIVE");done(p,"missing",0);});
                later(p,()->{
                    if(!allowed(p)) {cancel.run();return;}
                    if(p.getInventory().firstEmpty()<0) {
                        async(p,lot.id(),()->{market.transition(lot.id(),"PAYING","LIVE");done(p,"full",0);});
                        return;
                    }
                    settle(p,lot,economy);
                },cancel);
            } else deliver(p,lot.id(),"returned");
        });
    }
    // Vault does not provide an atomic transfer. Never replay an ambiguous payment.
    private void settle(Player p,Lot lot,Economy economy) {
        double value=lot.price()/100.0;
        try {
            OfflinePlayer seller=Bukkit.getOfflinePlayer(lot.seller());
            if(!economy.withdrawPlayer(p,value).transactionSuccess()) {
                async(p,lot.id(),()->{market.transition(lot.id(),"PAYING","LIVE");done(p,"funds",0);});return;
            }
            if(!economy.depositPlayer(seller,value).transactionSuccess()) {
                if(!economy.depositPlayer(p,value).transactionSuccess()) throw new IllegalStateException("Hoàn tiền thất bại");
                async(p,lot.id(),()->{market.transition(lot.id(),"PAYING","LIVE");done(p,"failed",0);});return;
            }
            async(p,lot.id(),()->{
                market.transition(lot.id(),"PAYING","READY");
                Player online=Bukkit.getPlayer(lot.seller());
                if(online!=null) later(online,()->tell(online,"sold",lot.price()),null);
                deliver(p,lot.id(),"bought");
            });
        } catch(RuntimeException ex) {
            getLogger().log(Level.SEVERE,"Cần đối soát Vault: "+lot.id(),ex);done(p,"error",0);
        }
    }
    void claim(Player p,UUID id) {
        if(p.getInventory().firstEmpty()<0) {tell(p,"full",0);return;}
        if(begin(p)) async(p,id,()->deliver(p,id,"claimed"));
    }
    private void deliver(Player p,UUID id,String key) throws Exception {
        Lot lot=market.claim(p.getUniqueId(),id);
        if(lot==null) {done(p,"missing",0);return;}
        Runnable defer=()->async(p,lot.id(),()->{market.transition(lot.id(),"GIVING","READY");done(p,"waiting",0);});
        later(p,()->{
            int slot=p.getInventory().firstEmpty();
            if(slot<0 || !allowed(p)) {defer.run();return;}
            try {p.getInventory().setItem(slot,ItemStack.deserializeBytes(lot.item()));}
            catch(RuntimeException ex) {getLogger().log(Level.SEVERE,"Lỗi nhận vật phẩm "+lot.id(),ex);done(p,"error",0);return;}
            async(p,lot.id(),()->{market.transition(lot.id(),"GIVING",null);done(p,key,lot.price());});
        },defer);
    }
    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args) {
        if(!(sender instanceof Player p)) {sender.sendMessage(LegacyComponentSerializer.legacyAmpersand().deserialize(messages.getString("player","")));return true;}
        menu.reset(p);
        if(args.length==0) menu.browse(p,Page.HOME,null);
        else if(args.length==1 && args[0].equalsIgnoreCase("mine")) menu.mine(p,Page.HOME);
        else if(args.length==1 && args[0].equalsIgnoreCase("expired")) menu.browse(p,Page.EXPIRED,()->menu.browse(p,Page.HOME,null));
        else if(args.length==1 && args[0].equalsIgnoreCase("claim")) menu.browse(p,Page.EXPIRED,()->menu.browse(p,Page.HOME,null));
        else if(args.length==2 && args[0].equalsIgnoreCase("sell")) {
            long price=parse(args[1]);var stack=p.getInventory().getItemInMainHand().clone();
            if(!p.hasPermission("vneseah.sell")) tell(p,"denied",0);
            else if(price<1) tell(p,"invalid",0);
            else if(stack.isEmpty()||stack.getAmount()>stack.getMaxStackSize()) tell(p,"hand",0);
            else menu.confirm(p,stack,price,"đăɴɢ ʙáɴ",()->list(p,stack,price),null);
        } else tell(p,"usage",0);
        return true;
    }
    @Override public List<String> onTabComplete(CommandSender s,Command c,String a,String[] args) {
        return args.length==1?List.of("sell","mine","expired","claim"):List.of();
    }
}
