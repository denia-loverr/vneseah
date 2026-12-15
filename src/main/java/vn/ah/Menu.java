package vn.ah;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.registry.data.dialog.*;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.*;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.BlockStateMeta;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.*;
import static vn.ah.Market.*;

final class Menu implements Listener {
    private final Auction plugin;
    private final Map<UUID,Object> active=new ConcurrentHashMap<>();
    private record Prompt(Player player,Page page,Runnable parent,boolean chat) {}
    Menu(Auction plugin){this.plugin=plugin;}
    void reset(Player p){active.remove(p.getUniqueId());}
    void shutdown(){
        for(Object o:active.values()) if(o instanceof Screen s && Bukkit.isOwnedByCurrentRegion(s.player)) s.player.closeInventory();
        active.clear();
    }
    private static Component plain(String label,TextColor color){return text(label,color).decoration(TextDecoration.ITALIC,false);}
    private static String sortLabel(Sort sort) {
        return switch (sort) {
            case NEW -> "Mới nhất";
            case LOW -> "Giá thấp nhất";
            case HIGH -> "Giá cao nhất";
        };
    }
    private static Component detail(String label,String value){
        return plain("• ",DARK_GRAY).append(plain(label+": ",WHITE)).append(plain(value,TextColor.color(0x74F6B1)));
    }
    private final class Screen implements InventoryHolder {
        final Inventory inv;
        final Player player;
        final Runnable back;
        final Map<Integer,Runnable> left=new HashMap<>(),right=new HashMap<>();
        Screen(Player p,String title,Runnable back){
            this(p,title,back,54);
        }
        Screen(Player p,String title,Runnable back,int size){
            player=p;this.back=back;inv=Bukkit.createInventory(this,size,text(title,DARK_GRAY));
            if(back!=null && size==54) control(45,Material.RED_STAINED_GLASS_PANE,"ǫᴜᴀʏ ʟạɪ","Quay lại màn hình trước",back);
        }
        public Inventory getInventory(){return inv;}
        void control(int slot,Material mat,String title,String hint,Runnable action){
            control(slot, mat, title, List.of(plain(hint, WHITE)), action);
        }
        void control(int slot, Material mat, String title, List<Component> lore, Runnable action) {
            var stack=ItemStack.of(mat);
            stack.editMeta(meta -> {
                meta.displayName(plain(title, TextColor.color(0x74F6B1)));
                meta.lore(lore);
            });
            inv.setItem(slot,stack);left.put(slot,action);
        }
        void show(){if(player.openInventory(inv)!=null) active.put(player.getUniqueId(),this);}
    }
    void mine(Player p,Page previous){browse(p,new Page(true,"",Sort.NEW,0),()->browse(p,previous,null));}
    private static Component countdown(long deadline,boolean expired,long now){
        long seconds=Math.max(1,(deadline-now)/1000L);
        long minutes=seconds/60;
        long hours=minutes/60;
        String remaining=seconds<60?seconds+" giây":minutes<60?minutes+" phút "+seconds%60+" giây":
                hours<24?hours+" giờ "+minutes%60+" phút":hours/24+" ngày "+hours%24+" giờ";
        return detail(expired?"Xóa sau":"Hết hạn sau",remaining);
    }
    private record Timer(int slot,int line,long deadline) {}
    private void tick(Screen s,List<Timer> timers,boolean expired,Runnable reload){
        if(timers.isEmpty()) return;
        Player p=s.player;
        p.getScheduler().runAtFixedRate(plugin,task->{
            if(active.get(p.getUniqueId())!=s || p.getOpenInventory().getTopInventory().getHolder(false)!=s){
                task.cancel();return;
            }
            long now=System.currentTimeMillis();
            for(var timer:timers){
                if(now>=timer.deadline()){task.cancel();reload.run();return;}
                var item=s.inv.getItem(timer.slot());
                if(item==null) continue;
                var lines=item.lore();
                if(lines==null || lines.size()<=timer.line()) continue;
                var line=countdown(timer.deadline(),expired,now);
                if(line.equals(lines.get(timer.line()))) continue;
                var updated=new ArrayList<>(lines);
                updated.set(timer.line(),line);
                item.lore(updated);
                s.inv.setItem(timer.slot(),item);
            }
        },null,20L,20L);
    }
    void browse(Player p,Page page,Runnable parent){
        UUID id=p.getUniqueId();Object token=new Object();active.put(id,token);
        plugin.async(p,null,()->{
            var lots=plugin.market.list(id,page);
            plugin.later(p,()->{
                if(!active.remove(id,token)) return;
                if(lots.isEmpty() && page.index()>0){browse(p,page.at(page.index()-1),parent);return;}
                Screen s=new Screen(p,(page.expired()?"ɴʜậɴ đồ":page.mine()?"đồ ᴄủᴀ ᴛôɪ":"ᴄʜợ đấᴜ ɢɪá")+" (Page "+(page.index()+1)+")",parent);
                Runnable reload=()->browse(p,page,parent);
                List<Timer> timers=new ArrayList<>();
                for(int i=0;i<Math.min(45,lots.size());i++) {
                    var lot=lots.get(i);
                    ItemStack stack;
                    try {
                        stack=ItemStack.deserializeBytes(lot.item());
                        if(stack.isEmpty()) throw new IllegalArgumentException("Vật phẩm trống");
                    } catch(RuntimeException ex) {
                        s.control(i,Material.BARRIER,"ᴋʜôɴɢ ᴛươɴɢ ᴛʜíᴄʜ","Không thể đọc vật phẩm trên phiên bản này",()->plugin.tell(p,"error",0));
                        continue;
                    }
                    boolean own=lot.seller().equals(id);
                    boolean box=stack.getType().name().endsWith("SHULKER_BOX");
                    var icon=stack.clone();
                    int slot=i;
                    icon.editMeta(meta->{
                        List<Component> lore=new ArrayList<>();if(meta.hasLore()) lore.addAll(meta.lore());
                        lore.add(detail("Giá bán","$"+money(lot.price())));
                        lore.add(detail("Người bán",lot.name()));
                        if(lot.ready()) lore.add(detail("Trạng thái","Chờ nhận"));
                        else {
                            long deadline=lot.created()+(page.expired()?DELETE:SALE);
                            timers.add(new Timer(slot,lore.size(),deadline));
                            lore.add(countdown(deadline,page.expired(),System.currentTimeMillis()));
                        }
                        lore.add(Component.empty());
                        lore.add(plain(page.expired()?"Trái: Nhận đồ":own?"Trái: Thu hồi":"Trái: Mua",GRAY));
                        if(box) lore.add(plain("Phải: Xem bên trong",GRAY));
                        meta.lore(lore);
                    });
                    s.inv.setItem(i,icon);
                    if(page.expired()) s.left.put(i,()->{
                        p.closeInventory();
                        if(lot.ready()) plugin.claim(p,lot.id()); else plugin.purchase(p,lot,true);
                    });
                    else s.left.put(i,()->confirm(p,stack,lot.price(),own?"ᴛʜᴜ ʜồɪ":"ᴍᴜᴀ",()->plugin.purchase(p,lot,own),reload));
                    if(box) s.right.put(i,()->preview(p,stack,reload));
                }
                if(lots.isEmpty()) s.control(22,Material.BARRIER,"ᴛʀốɴɢ","Không có vật phẩm",reload);
                if(page.index()>0) s.control(parent==null?45:46,Material.ARROW,"← ᴛʀᴀɴɢ ᴛʀướᴄ","Xem trang trước",()->browse(p,page.at(page.index()-1),parent));
                if(lots.size()>45) s.control(53,Material.ARROW,"ᴛʀᴀɴɢ sᴀᴜ →","Xem trang sau",()->browse(p,page.at(page.index()+1),parent));
                var sortLore = Arrays.stream(Sort.values())
                        .map(sort -> plain("• " + sortLabel(sort), sort == page.sort() ? TextColor.color(0x74F6B1) : WHITE))
                        .toList();
                s.control(47, Material.CAULDRON, "sắᴘ xếᴘ", sortLore, () -> browse(p, page.cycle(), parent));
                s.control(48,Material.COMPASS,"ᴛìᴍ ᴋɪếᴍ",page.query().isBlank()?"Nhập tên vật phẩm":"Đang tìm: "+page.query(),()->search(p,page,parent));
                s.control(49,Material.ANVIL,"ʟàᴍ ᴍớɪ","Cập nhật danh sách",reload);
                if(!page.mine()) s.control(50,Material.CHEST,"đồ ᴄủᴀ ᴛôɪ","Xem và thu hồi hàng đang bán",()->mine(p,page));
                if(!page.expired()) s.control(51,Material.ENDER_CHEST,"ɴʜậɴ đồ","Xem và nhận vật phẩm",()->browse(p,Page.EXPIRED,reload));
                s.show();
                tick(s,timers,page.expired(),reload);
            },null);
        });
    }
    void confirm(Player p,ItemStack stack,long price,String title,Runnable yes,Runnable back){
        var s=new Screen(p,title,back,27);s.inv.setItem(13,stack.clone());
        s.control(11,Material.LIME_STAINED_GLASS_PANE,"xáᴄ ɴʜậɴ","Cả stack: $"+money(price),()->{p.closeInventory();yes.run();});
        s.control(15,Material.RED_STAINED_GLASS_PANE,"ʜủʏ","Hủy giao dịch",back==null?p::closeInventory:back);
        s.show();
    }
    private void preview(Player p,ItemStack stack,Runnable back){
        var s=new Screen(p,"xᴇᴍ ʜộᴘ sʜᴜʟᴋᴇʀ",back,27);
        if(stack.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box){
            var contents=box.getSnapshotInventory().getContents();
            for(int i=0;i<contents.length;i++) if(contents[i]!=null) s.inv.setItem(i,contents[i].clone());
        }
        s.show();
    }
    @EventHandler public void click(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder(false) instanceof Screen s)) return;
        e.setCancelled(true);
        if(!s.player.equals(e.getWhoClicked())) return;
        Runnable action=switch(e.getClick()){case LEFT->s.left.get(e.getRawSlot());case RIGHT->s.right.get(e.getRawSlot());default->null;};
        if(action==null || !active.remove(s.player.getUniqueId(),s)) return;
        plugin.clickSound(s.player);
        plugin.later(s.player,()->{if(s.player.getOpenInventory().getTopInventory().getHolder(false)==s && !active.containsKey(s.player.getUniqueId())) action.run();},null);
    }
    @EventHandler public void drag(InventoryDragEvent e){if(e.getView().getTopInventory().getHolder(false) instanceof Screen)e.setCancelled(true);}
    @EventHandler public void close(InventoryCloseEvent e){
        if(!(e.getInventory().getHolder(false) instanceof Screen s)) return;
        UUID id=s.player.getUniqueId();
        if(!active.remove(id,s)||s.back==null||!plugin.isEnabled()||e.getReason()!=InventoryCloseEvent.Reason.PLAYER) return;
        plugin.later(s.player,()->{if(!active.containsKey(id)&&s.player.getOpenInventory().getType()==InventoryType.CRAFTING)s.back.run();},null);
    }
    @EventHandler public void quit(PlayerQuitEvent e){reset(e.getPlayer());}
    private void search(Player p,Page page,Runnable parent){
        p.closeInventory();
        int protocol=Integer.MAX_VALUE;
        if(Bukkit.getPluginManager().isPluginEnabled("ViaVersion")) protocol=com.viaversion.viaversion.api.Via.getAPI().getPlayerProtocolVersion(p.getUniqueId()).getVersion();
        var prompt=new Prompt(p,page,parent,!dialogs(protocol)||plugin.getConfig().getBoolean("force-chat-search"));
        active.put(p.getUniqueId(),prompt);
        if(prompt.chat()) {
            plugin.tell(p,"search",0);
            p.getScheduler().runDelayed(plugin,t->{
                if(active.remove(p.getUniqueId(),prompt)){plugin.tell(p,"timeout",0);browse(p,page,parent);}
            },null,20L*Math.clamp(plugin.getConfig().getInt("chat-search-seconds",30),5,120));
            return;
        }
        var base=DialogBase.builder(text("Tìm vật phẩm")).canCloseWithEscape(true)
            .inputs(List.of(DialogInput.text("query",270,text("Tên vật phẩm"),true,page.query(),64,null))).build();
        var accept=ActionButton.builder(text("Tìm kiếm",GREEN)).width(270).action(DialogAction.customClick((r,who)->{
            if(who==p) answer(prompt,r==null?null:r.getText("query"));
        },ClickCallback.Options.builder().uses(1).build())).build();
        var cancel=ActionButton.builder(text("Quay lại")).width(270).action(DialogAction.customClick((r,who)->{
            if(who==p) answer(prompt,null);
        },ClickCallback.Options.builder().uses(1).build())).build();
        p.showDialog(Dialog.create(f->f.empty().base(base).type(DialogType.multiAction(List.of(accept),cancel,1))));
    }
    @EventHandler(priority=EventPriority.LOWEST) public void chat(AsyncChatEvent e){
        if(active.get(e.getPlayer().getUniqueId()) instanceof Prompt prompt && prompt.chat()){
            e.setCancelled(true);
            String text=PlainTextComponentSerializer.plainText().serialize(e.message()).strip();
            answer(prompt,text.equalsIgnoreCase("hủy")?null:text.equalsIgnoreCase("*")?"":text);
        }
    }
    private void answer(Prompt prompt,String result){
        Player p=prompt.player();
        if(!active.remove(p.getUniqueId(),prompt))return;
        Page page=prompt.page();
        plugin.later(p,()->{
            if(result==null) browse(p,page,prompt.parent());
            else browse(p,page.search(result.substring(0,Math.min(64,result.length())).strip()),()->browse(p,page,prompt.parent()));
        },null);
    }
}
