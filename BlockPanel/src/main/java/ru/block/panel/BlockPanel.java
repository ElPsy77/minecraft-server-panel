package ru.block.panel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitTask;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

public final class BlockPanel extends JavaPlugin implements Listener {
    private HttpServer http;
    private YamlConfiguration data;
    private File dataFile;
    private Path panelSettingsFile;
    private Path sharedPlayersFile;
    private BukkitTask shutdownTask;
    private volatile long shutdownAtMillis;
    private int shutdownNoticeIndex;
    private static final int[] SHUTDOWN_NOTICES={240,180,120,60,30,10,5,3,2,1};
    private final Map<UUID, PermissionAttachment> attachments = new ConcurrentHashMap<>();
    private final Set<String> moderatorPermissions = Set.of("minecraft.command.kick", "bukkit.command.kick", "minecraft.command.ban", "minecraft.command.pardon", "minecraft.command.teleport", "minecraft.command.tp");

    @Override public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "players.yml");
        panelSettingsFile = Paths.get(System.getProperty("user.dir"), "panel-settings.properties");
        sharedPlayersFile = Paths.get(System.getProperty("user.dir"), "panel-players.properties");
        if (!getDataFolder().exists()) getDataFolder().mkdirs();
        data = YamlConfiguration.loadConfiguration(dataFile);
        loadSharedPlayers();
        applySavedChunkSettings();
        getServer().getPluginManager().registerEvents(this, this);
        for (Player p : Bukkit.getOnlinePlayers()) applyRole(p);
        try {
            int port = getConfig().getInt("panel.port", 8765);
            String bind = getConfig().getString("panel.bind", "0.0.0.0");
            http = HttpServer.create(new InetSocketAddress(bind, port), 0);
            http.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "BlockPanel-HTTP"); t.setDaemon(true); return t; }));
            http.createContext("/", this::handle);
            http.start();
            getLogger().info("Admin panel listening on " + bind + ":" + port + " (LAN only by Windows Firewall)");
        } catch (Exception e) { getLogger().severe("Could not start admin panel: " + e.getMessage()); }
    }

    @Override public void onDisable() {
        if (http != null) http.stop(0);
        for (var entry : attachments.entrySet()) { Player p = Bukkit.getPlayer(entry.getKey()); if (p != null) p.removeAttachment(entry.getValue()); }
        attachments.clear();
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        Player p=e.getPlayer(); String pending="pending-"+p.getName().toLowerCase(Locale.ROOT),id=p.getUniqueId().toString();
        if(data.getConfigurationSection("players."+pending)!=null){for(String field:List.of("name","role","mode","keepInventory")){Object value=data.get("players."+pending+"."+field);if(value!=null)data.set("players."+id+"."+field,value);}data.set("players."+pending,null);saveData();}
        String mode=data.getString("players."+id+".mode", "");
        if (!mode.isBlank()) try { p.setGameMode(GameMode.valueOf(mode)); } catch (IllegalArgumentException ignored) {}
        applyRole(p);
    }
    @EventHandler public void onQuit(PlayerQuitEvent e) { PermissionAttachment a=attachments.remove(e.getPlayer().getUniqueId()); if(a!=null) e.getPlayer().removeAttachment(a); }

    @EventHandler public void onDeath(PlayerDeathEvent e) {
        if (!data.getBoolean("players." + e.getEntity().getUniqueId() + ".keepInventory", false)) return;
        e.setKeepInventory(true);
        e.setKeepLevel(true);
        e.setDroppedExp(0);
    }

    private void applyRole(Player p) {
        PermissionAttachment old=attachments.remove(p.getUniqueId()); if(old!=null) p.removeAttachment(old);
        String role=data.getString("players."+p.getUniqueId()+".role", "Игрок");
        if ("Модератор".equals(role)) { PermissionAttachment a=p.addAttachment(this); for(String perm:moderatorPermissions) a.setPermission(perm,true); attachments.put(p.getUniqueId(),a); }
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            String path=x.getRequestURI().getPath();
            if (path.equals("/api/login") && x.getRequestMethod().equals("POST")) {
                String pass=field(readBody(x), "password");
                boolean ok=constantEquals(pass, getConfig().getString("panel.password", ""));
                json(x, ok?200:401, ok?"{\"token\":\""+esc(pass)+"\"}":"{\"error\":\"Неверный пароль\"}"); return;
            }
            if (path.startsWith("/api/")) {
                if (!authorized(x)) { json(x,401,"{\"error\":\"Требуется вход\"}"); return; }
                if (path.equals("/api/players") && x.getRequestMethod().equals("GET")) { json(x,200,sync(this::playersJson)); return; }
                if (path.equals("/api/role") && x.getRequestMethod().equals("POST")) { String b=readBody(x), name=field(b,"name"), uuid=field(b,"uuid"), role=field(b,"role"); json(x,200,sync(()->setRole(name,uuid,role))); return; }
                if (path.equals("/api/mode") && x.getRequestMethod().equals("POST")) { String b=readBody(x), name=field(b,"name"), uuid=field(b,"uuid"), mode=field(b,"mode"); json(x,200,sync(()->setMode(name,uuid,mode))); return; }
                if (path.equals("/api/keep-inventory") && x.getRequestMethod().equals("POST")) { String b=readBody(x), name=field(b,"name"), uuid=field(b,"uuid"); boolean enabled=booleanField(b,"enabled"); json(x,200,sync(()->setKeepInventory(name,uuid,enabled))); return; }
                if (path.equals("/api/settings/chunks") && x.getRequestMethod().equals("POST")) { String b=readBody(x); int view=integerField(b,"viewDistance"), simulation=integerField(b,"simulationDistance"); json(x,200,sync(()->setChunkSettings(view,simulation))); return; }
                if (path.equals("/api/settings/chunks") && x.getRequestMethod().equals("GET")) { json(x,200,chunkSettingsJson()); return; }
                if (path.equals("/api/settings/bedrock-advertise") && x.getRequestMethod().equals("POST")) { String address=field(readBody(x),"address"); json(x,200,sync(()->setBedrockAdvertisement(address))); return; }
                if (path.equals("/api/stop/schedule") && x.getRequestMethod().equals("GET")) { json(x,200,stopScheduleJson()); return; }
                if (path.equals("/api/stop/schedule") && x.getRequestMethod().equals("POST")) { int delay=integerField(readBody(x),"delaySeconds"); json(x,200,sync(()->scheduleShutdown(delay))); return; }
                if (path.equals("/api/stop/cancel") && x.getRequestMethod().equals("POST")) { json(x,200,sync(this::cancelShutdown)); return; }
                if (path.equals("/api/stop") && x.getRequestMethod().equals("POST")) { Bukkit.getScheduler().runTaskLater(this, Bukkit::shutdown, 1L); json(x,200,"{\"ok\":true}"); return; }
                if (path.equals("/api/add") && x.getRequestMethod().equals("POST")) { String b=readBody(x), name=field(b,"name"), role=field(b,"role"); json(x,200,sync(()->add(name,role))); return; }
                json(x,404,"{\"error\":\"Не найдено\"}"); return;
            }
            String asset = path.equals("/") ? "panel/index.html" : "panel/"+path.substring(1);
            if (!Set.of("panel/index.html","panel/app.js","panel/styles.css").contains(asset)) { x.sendResponseHeaders(404,-1); return; }
            try(InputStream in=getResource(asset)){ if(in==null){x.sendResponseHeaders(404,-1);return;} byte[] bytes=in.readAllBytes(); x.getResponseHeaders().set("Content-Type", asset.endsWith(".css")?"text/css; charset=utf-8":asset.endsWith(".js")?"application/javascript; charset=utf-8":"text/html; charset=utf-8"); x.getResponseHeaders().set("Cache-Control","no-store"); x.sendResponseHeaders(200,bytes.length); x.getResponseBody().write(bytes); }
        } catch (Exception e) { getLogger().warning("Panel request failed: "+e); try{json(x,500,"{\"error\":\"Ошибка сервера\"}");}catch(Exception ignored){} }
        finally { x.close(); }
    }

    private String playersJson() {
        Map<UUID,OfflinePlayer> all=new LinkedHashMap<>(); for(OfflinePlayer p:Bukkit.getOfflinePlayers()) if(p.getName()!=null) all.put(p.getUniqueId(),p);
        for(String key:data.getConfigurationSection("players") == null ? Collections.<String>emptySet() : data.getConfigurationSection("players").getKeys(false)) try { UUID id=UUID.fromString(key); OfflinePlayer p=Bukkit.getOfflinePlayer(id); if(p.getName()!=null) all.putIfAbsent(id,p); } catch(Exception ignored){}
        List<String> rows=new ArrayList<>();
        for(OfflinePlayer op:all.values()) { UUID id=op.getUniqueId(); Player p=op.getPlayer(); String role=data.getString("players."+id+".role", op.isOp()?"Администратор":"Игрок"); String mode=p!=null?p.getGameMode().name():data.getString("players."+id+".mode","SURVIVAL");
            rows.add("{\"name\":\""+esc(op.getName())+"\",\"id\":\""+id+"\",\"online\":"+(p!=null)+",\"mode\":\""+modeRu(mode)+"\",\"role\":\""+esc(role)+"\",\"keepInventory\":"+data.getBoolean("players."+id+".keepInventory",false)+",\"seen\":\""+(p!=null?"Сейчас":relative(op.getLastPlayed()))+"\",\"color\":\"#486146\",\"face\":\"✦\"}");
        }
        return "{\"players\":["+String.join(",",rows)+"],\"maxPlayers\":"+Bukkit.getMaxPlayers()+",\"online\":"+Bukkit.getOnlinePlayers().size()+"}";
    }
    private String setRole(String name,String uuid,String role) {
        if(!validName(name)||!Set.of("Игрок","Модератор","Администратор").contains(role)) return "{\"error\":\"Имя или роль некорректны\"}";
        OfflinePlayer op=offline(name,uuid); UUID id=op.getUniqueId(); data.set("players."+id+".name",name); data.set("players."+id+".role",role); saveData();
        op.setOp("Администратор".equals(role)); Player p=op.getPlayer(); if(p!=null) applyRole(p);
        return "{\"ok\":true}";
    }
    private String setMode(String name,String uuid,String mode) {
        if(!validName(name)) return "{\"error\":\"Имя некорректно\"}";
        String val=modeEnum(mode); if(val==null) return "{\"error\":\"Режим некорректен\"}";
        OfflinePlayer op=offline(name,uuid); data.set("players."+op.getUniqueId()+".name",name); data.set("players."+op.getUniqueId()+".mode",val); saveData();
        Player p=op.getPlayer(); if(p!=null) p.setGameMode(GameMode.valueOf(val)); return "{\"ok\":true}";
    }
    private String setKeepInventory(String name,String uuid,boolean enabled) {
        if(!validName(name)) return "{\"error\":\"Имя некорректно\"}";
        OfflinePlayer op=offline(name,uuid); UUID id=op.getUniqueId();
        data.set("players."+id+".name",name); data.set("players."+id+".keepInventory",enabled); saveData();
        return "{\"ok\":true,\"enabled\":"+enabled+"}";
    }
    private String scheduleShutdown(int delaySeconds) {
        if(!Set.of(30,60,300).contains(delaySeconds))return "{\"error\":\"Выбери срок: 30 секунд, 1 или 5 минут\"}";
        if(shutdownTask!=null&&!shutdownTask.isCancelled())return "{\"error\":\"Остановка уже запланирована. Сначала отмени текущий таймер.\"}";
        shutdownAtMillis=System.currentTimeMillis()+delaySeconds*1000L;shutdownNoticeIndex=0;while(shutdownNoticeIndex<SHUTDOWN_NOTICES.length&&SHUTDOWN_NOTICES[shutdownNoticeIndex]>=delaySeconds)shutdownNoticeIndex++;
        Bukkit.broadcastMessage("Блок: сервер Paper · "+getConfig().getString("server.world",Bukkit.getWorlds().isEmpty()?"мир":Bukkit.getWorlds().get(0).getName())+" будет выключен через "+durationText(delaySeconds)+". Сохраните вещи и завершите дела.");
        shutdownTask=Bukkit.getScheduler().runTaskTimer(this,()->tickShutdownSchedule(),20L,20L);return stopScheduleJson();
    }
    private void tickShutdownSchedule(){
        int remaining=(int)Math.ceil((shutdownAtMillis-System.currentTimeMillis())/1000.0);
        if(remaining<=0){shutdownAtMillis=0;shutdownTask=null;Bukkit.broadcastMessage("Блок: сервер выключается сейчас. До встречи!");Bukkit.shutdown();return;}
        while(shutdownNoticeIndex<SHUTDOWN_NOTICES.length&&remaining<=SHUTDOWN_NOTICES[shutdownNoticeIndex]){int notice=SHUTDOWN_NOTICES[shutdownNoticeIndex++];Bukkit.broadcastMessage("Блок: сервер Paper будет выключен через "+durationText(notice)+".");}
    }
    private String cancelShutdown(){
        if(shutdownTask==null||shutdownTask.isCancelled())return "{\"error\":\"Запланированного выключения нет\"}";
        shutdownTask.cancel();shutdownTask=null;shutdownAtMillis=0;shutdownNoticeIndex=0;Bukkit.broadcastMessage("Блок: запланированное выключение сервера отменено.");return "{\"ok\":true,\"scheduled\":false}";
    }
    private String stopScheduleJson(){long deadline=shutdownAtMillis;int remaining=deadline==0?0:(int)Math.max(0,Math.ceil((deadline-System.currentTimeMillis())/1000.0));return "{\"ok\":true,\"scheduled\":"+(deadline>0)+",\"remainingSeconds\":"+remaining+"}";}
    private static String durationText(int seconds){if(seconds<60)return seconds+" секунд";int minutes=seconds/60,mod=minutes%10;String unit=(minutes%100>=11&&minutes%100<=14)?"минут":mod==1?"минуту":mod>=2&&mod<=4?"минуты":"минут";return minutes+" "+unit;}

    private String setChunkSettings(int viewDistance,int simulationDistance) throws IOException {
        if(viewDistance<2||viewDistance>32||simulationDistance<2||simulationDistance>12)
            return "{\"error\":\"Дальность видимости должна быть 2–32, симуляции — 2–12\"}";
        Properties settings=loadPanelSettings();
        settings.setProperty("view-distance",Integer.toString(viewDistance));
        settings.setProperty("simulation-distance",Integer.toString(simulationDistance));
        try(OutputStream out=Files.newOutputStream(panelSettingsFile)){settings.store(out,"BlockPanel settings");}
        for(World world:Bukkit.getWorlds()){world.setViewDistance(viewDistance);world.setSimulationDistance(simulationDistance);}
        return "{\"ok\":true,\"viewDistance\":"+viewDistance+",\"simulationDistance\":"+simulationDistance+"}";
    }
    private String chunkSettingsJson() {
        Properties p=loadPanelSettings();
        World world=Bukkit.getWorlds().isEmpty()?null:Bukkit.getWorlds().get(0);
        int view=world==null?Bukkit.getServer().getViewDistance():world.getViewDistance(),simulation=world==null?Bukkit.getServer().getSimulationDistance():world.getSimulationDistance();
        return "{\"viewDistance\":"+intProperty(p,"view-distance",view)+",\"simulationDistance\":"+intProperty(p,"simulation-distance",simulation)+"}";
    }
    private String setBedrockAdvertisement(String address) throws IOException {
        if(address==null||!address.matches("(?i)[a-z0-9.-]{1,253}:([1-9][0-9]{0,4})")) return "{\"error\":\"Адрес Geyser должен быть в формате адрес:порт\"}";
        int colon=address.lastIndexOf(':');int port;
        try{port=Integer.parseInt(address.substring(colon+1));}catch(NumberFormatException e){return "{\"error\":\"Порт Geyser некорректен\"}";}
        if(port<1||port>65535)return "{\"error\":\"Порт Geyser должен быть от 1 до 65535\"}";
        Path geyser=Paths.get(System.getProperty("user.dir"),"plugins","Geyser-Spigot","config.yml");
        if(!Files.isRegularFile(geyser))return "{\"error\":\"Не найден конфиг Geyser\"}";
        String current=Files.readString(geyser,StandardCharsets.UTF_8);
        Pattern pattern=Pattern.compile("(?m)^(\\s*advertise-addresses:\\s*\\R\\s*-\\s*)[^\\r\\n]+$");Matcher matcher=pattern.matcher(current);
        if(!matcher.find())return "{\"error\":\"В конфиге Geyser не найден advertise-addresses\"}";
        String updated=matcher.replaceFirst(Matcher.quoteReplacement(matcher.group(1)+address));
        Path temp=geyser.resolveSibling("config.yml.panel-tmp");Files.writeString(temp,updated,StandardCharsets.UTF_8);
        try{Files.move(temp,geyser,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
        catch(AtomicMoveNotSupportedException e){Files.move(temp,geyser,StandardCopyOption.REPLACE_EXISTING);}
        boolean reload=Bukkit.dispatchCommand(Bukkit.getConsoleSender(),"geyser reload");
        if(!reload)return "{\"ok\":true,\"restartRequired\":true}";
        return "{\"ok\":true,\"reloaded\":true}";
    }
    private void applySavedChunkSettings() {
        Properties p=loadPanelSettings();
        World world=Bukkit.getWorlds().isEmpty()?null:Bukkit.getWorlds().get(0);
        int view=intProperty(p,"view-distance",world==null?Bukkit.getServer().getViewDistance():world.getViewDistance()), simulation=intProperty(p,"simulation-distance",world==null?Bukkit.getServer().getSimulationDistance():world.getSimulationDistance());
        if(view>=2&&view<=32) for(World w:Bukkit.getWorlds())w.setViewDistance(view);
        if(simulation>=2&&simulation<=12) for(World w:Bukkit.getWorlds())w.setSimulationDistance(simulation);
    }
    private Properties loadPanelSettings() {
        Properties p=new Properties();
        if(panelSettingsFile!=null&&Files.isRegularFile(panelSettingsFile)) try(InputStream in=Files.newInputStream(panelSettingsFile)){p.load(in);}catch(IOException e){getLogger().warning("Could not read panel settings: "+e.getMessage());}
        return p;
    }
    private static int intProperty(Properties p,String key,int fallback){try{return Integer.parseInt(p.getProperty(key));}catch(Exception ignored){return fallback;}}
    private String add(String name,String role) {
        if(!validName(name)||!Set.of("Игрок","Модератор","Администратор").contains(role)) return "{\"error\":\"Проверьте имя игрока и роль\"}";
        OfflinePlayer op=Bukkit.getOfflinePlayer(name); UUID id=op.getUniqueId(); data.set("players."+id+".name",name); if(data.getString("players."+id+".mode")==null)data.set("players."+id+".mode","SURVIVAL"); data.set("players."+id+".role",role); saveData(); op.setOp("Администратор".equals(role)); if(op.getPlayer()!=null)applyRole(op.getPlayer()); return "{\"ok\":true}";
    }
    private void saveData(){try{data.save(dataFile);saveSharedPlayers();}catch(IOException e){throw new RuntimeException(e);}}
    private void loadSharedPlayers(){
        Properties shared=new Properties();boolean hasShared=false;
        if(Files.isRegularFile(sharedPlayersFile))try(InputStream in=Files.newInputStream(sharedPlayersFile)){shared.load(in);hasShared=shared.stringPropertyNames().stream().anyMatch(k->k.startsWith("player."));}catch(IOException e){getLogger().warning("Could not read shared player settings: "+e.getMessage());}
        if(hasShared){for(String key:shared.stringPropertyNames()){if(!key.startsWith("player."))continue;String rest=key.substring(7);int dot=rest.indexOf('.');if(dot<0)continue;String id=rest.substring(0,dot),field=rest.substring(dot+1);data.set("players."+id+"."+field,shared.getProperty(key));}}
        else try{saveSharedPlayers();}catch(IOException e){getLogger().warning("Could not initialize shared player settings: "+e.getMessage());}
    }
    private void saveSharedPlayers()throws IOException{
        Properties shared=new Properties();
        if(data.getConfigurationSection("players")!=null)for(String id:data.getConfigurationSection("players").getKeys(false))for(String field:List.of("name","role","mode","keepInventory")){Object value=data.get("players."+id+"."+field);if(value!=null)shared.setProperty("player."+id+"."+field,String.valueOf(value));}
        Path temp=sharedPlayersFile.resolveSibling(sharedPlayersFile.getFileName()+".tmp");try(OutputStream out=Files.newOutputStream(temp)){shared.store(out,"Shared player settings for Paper and Fabric");}try{Files.move(temp,sharedPlayersFile,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(temp,sharedPlayersFile,StandardCopyOption.REPLACE_EXISTING);}
    }
    private static String modeRu(String m){return switch(m){case "CREATIVE"->"Творческий";case "ADVENTURE"->"Приключение";case "SPECTATOR"->"Наблюдатель";default->"Выживание";};}
    private static String modeEnum(String m){return switch(m){case "Выживание"->"SURVIVAL";case "Творческий"->"CREATIVE";case "Приключение"->"ADVENTURE";case "Наблюдатель"->"SPECTATOR";default->null;};}
    private static String relative(long ms){if(ms<=0)return "Неизвестно";long mins=Math.max(0,(System.currentTimeMillis()-ms)/60000);return mins<1?"Меньше минуты назад":mins<60?mins+" мин назад":mins<1440?(mins/60)+" ч назад":Instant.ofEpochMilli(ms).toString().substring(0,10);}
    private static boolean validName(String s){return s!=null&&s.matches("\\.?[A-Za-z0-9_]{3,16}");}
    private static OfflinePlayer offline(String name,String uuid){try{if(uuid!=null&&!uuid.isBlank())return Bukkit.getOfflinePlayer(UUID.fromString(uuid));}catch(IllegalArgumentException ignored){}return Bukkit.getOfflinePlayer(name);}
    private boolean authorized(HttpExchange x){return constantEquals(x.getRequestHeaders().getFirst("Authorization"),"Bearer "+getConfig().getString("panel.password",""));}
    private static boolean constantEquals(String a,String b){if(a==null||b==null)return false;return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8));}
    private static String readBody(HttpExchange x)throws IOException{return new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);}
    private static String field(String body,String key){Matcher m=Pattern.compile("\\\""+Pattern.quote(key)+"\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"").matcher(body);if(!m.find())return "";return m.group(1).replace("\\\"","\"").replace("\\\\","\\");}
    private static boolean booleanField(String body,String key){Matcher m=Pattern.compile("\\\""+Pattern.quote(key)+"\\\"\\s*:\\s*(true|false)",Pattern.CASE_INSENSITIVE).matcher(body);return m.find()&&Boolean.parseBoolean(m.group(1));}
    private static int integerField(String body,String key){Matcher m=Pattern.compile("\\\""+Pattern.quote(key)+"\\\"\\s*:\\s*(\\d+)").matcher(body);if(!m.find())return -1;try{return Integer.parseInt(m.group(1));}catch(NumberFormatException e){return -1;}}
    private static String esc(String s){if(s==null)return "";return s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","");}
    private static void json(HttpExchange x,int code,String body)throws IOException{byte[] b=body.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");x.getResponseHeaders().set("Cache-Control","no-store");x.sendResponseHeaders(code,b.length);x.getResponseBody().write(b);}
    private <T> T sync(Callable<T> c)throws Exception{return Bukkit.getScheduler().callSyncMethod(this,c).get(15,TimeUnit.SECONDS);}
}
