package ru.block.panelfabric;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.GameType;

import javax.crypto.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

public final class BlockPanelFabric implements ModInitializer {
    private static final int PORT=8766;
    private static volatile MinecraftServer server;
    private static HttpServer http;
    private static String password="";
    private static volatile long stopAtMillis;
    private static final int[] STOP_NOTICES={240,180,120,60,30,10,5,3,2,1};
    private static int nextStopNotice;

    @Override public void onInitialize(){
        ServerLifecycleEvents.SERVER_STARTED.register(s->{server=s;try{startApi();}catch(Exception e){System.err.println("BlockPanel Fabric: API не запущен: "+e.getMessage());}});
        ServerLifecycleEvents.SERVER_STOPPING.register(s->{if(http!=null){http.stop(0);http=null;}server=null;});
        ServerTickEvents.END_SERVER_TICK.register(BlockPanelFabric::tickStopSchedule);
        ServerPlayConnectionEvents.JOIN.register((handler,sender,s)->{
            ServerPlayer player=handler.player;String name=player.getGameProfile().name(),id=player.getUUID().toString();
            String pending=PlayerSettings.pendingId(name);if(pending!=null)PlayerSettings.migratePending(pending,id,name);else if(PlayerSettings.get(id,"name","").isBlank())PlayerSettings.set(id,"name",name);
            applyOnJoin(player);
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler,s)->PlayerSettings.set(handler.player.getUUID().toString(),"seen",Instant.now().toString().substring(0,10)));
        CommandRegistrationCallback.EVENT.register((dispatcher,buildContext,environment)->{
            for(String command:List.of("kick","ban","pardon","teleport","tp")){
                @SuppressWarnings("unchecked") CommandNode<net.minecraft.commands.CommandSourceStack> node=(CommandNode<net.minecraft.commands.CommandSourceStack>)dispatcher.getRoot().getChild(command);
                if(node==null)continue;var old=node.getRequirement();var builder=node.createBuilder();builder.requires(source->old.test(source)||(source.getEntity() instanceof ServerPlayer p&&"Модератор".equals(PlayerSettings.get(p.getUUID().toString(),"role",""))));var replacement=builder.build();for(CommandNode<net.minecraft.commands.CommandSourceStack> child:node.getChildren())replacement.addChild(child);dispatcher.getRoot().addChild(replacement);
            }
        });
    }

    private static void startApi()throws IOException{
        Path passwordFile=Paths.get(System.getProperty("user.dir"),"Панель-пароль.txt");Matcher m=Pattern.compile("(?m)^Пароль панели:\\s*(\\S+)").matcher(Files.readString(passwordFile,StandardCharsets.UTF_8));if(!m.find())throw new IOException("Не удалось прочитать пароль панели");password=m.group(1);
        http=HttpServer.create(new InetSocketAddress("127.0.0.1",PORT),0);http.setExecutor(Executors.newCachedThreadPool(r->{Thread t=new Thread(r,"BlockPanel-Fabric-HTTP");t.setDaemon(true);return t;}));http.createContext("/",BlockPanelFabric::handle);http.start();System.out.println("BlockPanel Fabric bridge listening on 127.0.0.1:"+PORT);
    }

    private static void handle(HttpExchange x)throws IOException{
        try{
            if(!authorized(x)){json(x,401,"{\"error\":\"Требуется вход\"}");return;}
            String path=x.getRequestURI().getPath(),method=x.getRequestMethod();MinecraftServer s=server;if(s==null){json(x,503,"{\"error\":\"Minecraft сервер ещё запускается\"}");return;}
            if(path.equals("/api/players")&&method.equals("GET")){json(x,200,sync(s,()->playersJson(s)));return;}
            if(path.equals("/api/role")&&method.equals("POST")){String b=readBody(x),name=field(b,"name"),uuid=field(b,"uuid"),role=field(b,"role");json(x,200,sync(s,()->setRole(s,name,uuid,role)));return;}
            if(path.equals("/api/mode")&&method.equals("POST")){String b=readBody(x),name=field(b,"name"),uuid=field(b,"uuid"),mode=modeEnum(field(b,"mode"));if(mode==null){json(x,400,"{\"error\":\"Режим некорректен\"}");return;}json(x,200,sync(s,()->setMode(s,name,uuid,mode)));return;}
            if(path.equals("/api/keep-inventory")&&method.equals("POST")){String b=readBody(x),name=field(b,"name"),uuid=field(b,"uuid");boolean enabled=bool(b,"enabled");json(x,200,sync(s,()->setKeepInventory(s,name,uuid,enabled)));return;}
            if(path.equals("/api/add")&&method.equals("POST")){String b=readBody(x),name=field(b,"name"),role=field(b,"role");json(x,200,sync(s,()->add(s,name,role)));return;}
            if(path.equals("/api/settings/chunks")&&method.equals("GET")){json(x,200,chunksJson(s));return;}
            if(path.equals("/api/settings/chunks")&&method.equals("POST")){String b=readBody(x);int view=integer(b,"viewDistance"),simulation=integer(b,"simulationDistance");String result=sync(s,()->setChunks(s,view,simulation));json(x,result.contains("\"error\"")?400:200,result);return;}
            if(path.equals("/api/settings/bedrock-advertise")&&method.equals("POST")){String address=field(readBody(x),"address");json(x,200,setBedrockAddress(s,address));return;}
            if(path.equals("/api/stop/schedule")&&method.equals("GET")){json(x,200,stopScheduleJson());return;}
            if(path.equals("/api/stop/schedule")&&method.equals("POST")){int delay=integer(readBody(x),"delaySeconds");json(x,200,sync(s,()->scheduleStop(s,delay)));return;}
            if(path.equals("/api/stop/cancel")&&method.equals("POST")){json(x,200,sync(s,()->cancelStop(s)));return;}
            if(path.equals("/api/stop")&&method.equals("POST")){s.execute(()->s.getCommands().performPrefixedCommand(s.createCommandSourceStack(),"stop"));json(x,200,"{\"ok\":true}");return;}
            json(x,404,"{\"error\":\"Не найдено\"}");
        }catch(TimeoutException e){json(x,503,"{\"error\":\"Сервер не ответил вовремя\"}");}
        catch(Exception e){System.err.println("BlockPanel Fabric API: "+e);json(x,500,"{\"error\":\"Ошибка Fabric-моста\"}");}
        finally{x.close();}
    }

    private static String playersJson(MinecraftServer s){
        Map<String,ServerPlayer> online=new LinkedHashMap<>();for(ServerPlayer p:s.getPlayerList().getPlayers())online.put(p.getUUID().toString(),p);
        Set<String> ids=new LinkedHashSet<>(PlayerSettings.ids());ids.addAll(online.keySet());List<String> rows=new ArrayList<>();
        for(String id:ids){ServerPlayer player=online.get(id);String name=player==null?PlayerSettings.get(id,"name",""):player.getGameProfile().name();if(name.isBlank())continue;String mode=player==null?PlayerSettings.get(id,"mode","SURVIVAL"):player.gameMode.getGameModeForPlayer().name();String role=PlayerSettings.get(id,"role","Игрок");String last=player!=null?"Сейчас":PlayerSettings.get(id,"seen","Неизвестно");
            rows.add("{\"name\":\""+esc(name)+"\",\"id\":\""+esc(id)+"\",\"online\":"+(player!=null)+",\"mode\":\""+modeRu(mode)+"\",\"role\":\""+esc(role)+"\",\"keepInventory\":"+Boolean.parseBoolean(PlayerSettings.get(id,"keepInventory","false"))+",\"seen\":\""+esc(last)+"\",\"color\":\"#486146\",\"face\":\"✦\"}");}
        return "{\"players\":["+String.join(",",rows)+"],\"maxPlayers\":"+s.getPlayerList().getMaxPlayers()+",\"online\":"+online.size()+"}";
    }
    private static String scheduleStop(MinecraftServer s,int delay){
        if(!List.of(30,60,300).contains(delay))return error("Выбери срок: 30 секунд, 1 или 5 минут");
        if(stopAtMillis>System.currentTimeMillis())return error("Остановка уже запланирована. Сначала отмени текущий таймер.");
        stopAtMillis=System.currentTimeMillis()+delay*1000L;nextStopNotice=0;while(nextStopNotice<STOP_NOTICES.length&&STOP_NOTICES[nextStopNotice]>=delay)nextStopNotice++;
        announce(s,"Блок: сервер "+runtimeAndWorld(s)+" будет выключен через "+durationText(delay)+". Сохраните вещи и завершите дела.");return stopScheduleJson();
    }
    private static String cancelStop(MinecraftServer s){if(stopAtMillis==0)return error("Запланированного выключения нет");stopAtMillis=0;nextStopNotice=0;announce(s,"Блок: запланированное выключение сервера отменено.");return "{\"ok\":true,\"scheduled\":false}";}
    private static void tickStopSchedule(MinecraftServer s){long deadline=stopAtMillis;if(deadline==0)return;long left=deadline-System.currentTimeMillis();if(left<=0){stopAtMillis=0;announce(s,"Блок: сервер выключается сейчас. До встречи!");s.getCommands().performPrefixedCommand(s.createCommandSourceStack(),"stop");return;}int remaining=(int)Math.ceil(left/1000.0);while(nextStopNotice<STOP_NOTICES.length&&remaining<=STOP_NOTICES[nextStopNotice]){int notice=STOP_NOTICES[nextStopNotice++];announce(s,"Блок: сервер "+runtimeAndWorld(s)+" выключится через "+durationText(notice)+".");}}
    private static String stopScheduleJson(){long deadline=stopAtMillis;int remaining=deadline==0?0:(int)Math.max(0,Math.ceil((deadline-System.currentTimeMillis())/1000.0));return "{\"ok\":true,\"scheduled\":"+(deadline>0)+",\"remainingSeconds\":"+remaining+"}";}
    private static String runtimeAndWorld(MinecraftServer s){return "Fabric · "+s.getWorldData().getLevelName();}
    private static String durationText(int seconds){if(seconds<60)return seconds+" секунд";int minutes=seconds/60,mod=minutes%10;String unit=(minutes%100>=11&&minutes%100<=14)?"минут":mod==1?"минуту":mod>=2&&mod<=4?"минуты":"минут";return minutes+" "+unit;}
    private static void announce(MinecraftServer s,String message){s.getPlayerList().broadcastSystemMessage(Component.literal(message),false);}
    private static String add(MinecraftServer s,String name,String role){if(!validName(name)||!validRole(role))return error("Проверьте имя игрока и роль");String id=identity(name,"");PlayerSettings.set(id,"name",name);PlayerSettings.set(id,"role",role);applyOp(s,name,role);return "{\"ok\":true}";}
    private static String setRole(MinecraftServer s,String name,String uuid,String role){if(!validName(name)||!validRole(role))return error("Имя или роль некорректны");String id=identity(name,uuid);PlayerSettings.set(id,"name",name);PlayerSettings.set(id,"role",role);applyOp(s,name,role);return "{\"ok\":true}";}
    private static String setMode(MinecraftServer s,String name,String uuid,String mode){if(!validName(name))return error("Имя некорректно");String id=identity(name,uuid);PlayerSettings.set(id,"name",name);PlayerSettings.set(id,"mode",mode);ServerPlayer p=find(s,name);if(p!=null)p.setGameMode(GameType.valueOf(mode));return "{\"ok\":true}";}
    private static String setKeepInventory(MinecraftServer s,String name,String uuid,boolean value){if(!validName(name))return error("Имя некорректно");String id=identity(name,uuid);PlayerSettings.set(id,"name",name);PlayerSettings.set(id,"keepInventory",Boolean.toString(value));return "{\"ok\":true,\"enabled\":"+value+"}";}
    private static void applyOnJoin(ServerPlayer p){String id=p.getUUID().toString(),mode=PlayerSettings.get(id,"mode","");if(!mode.isBlank())try{p.setGameMode(GameType.valueOf(mode));}catch(Exception ignored){}String role=PlayerSettings.get(id,"role",null);if(role!=null)applyOp(server,p.getGameProfile().name(),role);}
    private static void applyOp(MinecraftServer s,String name,String role){String command="Администратор".equals(role)?"op "+name:"deop "+name;s.execute(()->s.getCommands().performPrefixedCommand(s.createCommandSourceStack(),command));}
    private static ServerPlayer find(MinecraftServer s,String name){for(ServerPlayer p:s.getPlayerList().getPlayers())if(p.getGameProfile().name().equalsIgnoreCase(name))return p;return null;}
    private static String identity(String name,String uuid){try{if(uuid!=null&&!uuid.isBlank())return UUID.fromString(uuid).toString();}catch(Exception ignored){}String existing=PlayerSettings.idByName(name);return existing==null?"pending-"+name.toLowerCase(Locale.ROOT):existing;}
    private static String chunksJson(MinecraftServer s){Properties p=properties("panel-settings.properties");return "{\"viewDistance\":"+integerProperty(p,"view-distance",s.getPlayerList().getViewDistance())+",\"simulationDistance\":"+integerProperty(p,"simulation-distance",s.getPlayerList().getSimulationDistance())+"}";}
    private static String setChunks(MinecraftServer s,int view,int simulation){if(view<2||view>32||simulation<2||simulation>12)return error("Дальность видимости: 2–32; симуляции: 2–12");Properties panel=properties("panel-settings.properties"),server=properties("server.properties");panel.setProperty("view-distance",Integer.toString(view));panel.setProperty("simulation-distance",Integer.toString(simulation));server.setProperty("view-distance",Integer.toString(view));server.setProperty("simulation-distance",Integer.toString(simulation));saveProperties("panel-settings.properties",panel);saveProperties("server.properties",server);s.execute(()->{s.getPlayerList().setViewDistance(view);s.getPlayerList().setSimulationDistance(simulation);});return "{\"ok\":true,\"pendingRestart\":false,\"viewDistance\":"+view+",\"simulationDistance\":"+simulation+"}";}
    private static String setBedrockAddress(MinecraftServer s,String address){if(address==null||!address.matches("(?i)[a-z0-9.-]{1,253}:[1-9][0-9]{0,4}"))return error("Адрес Geyser должен быть в формате адрес:порт");Path file=Paths.get(System.getProperty("user.dir"),"plugins","Geyser-Fabric","config.yml");if(!Files.isRegularFile(file))return error("Не найден конфиг Geyser-Fabric");try{String current=Files.readString(file);Pattern pattern=Pattern.compile("(?m)^(\\s*advertise-addresses:\\s*\\R\\s*-\\s*)[^\\r\\n]+$");Matcher m=pattern.matcher(current);if(!m.find())return error("В конфиге Geyser не найден advertise-addresses");String updated=m.replaceFirst(Matcher.quoteReplacement(m.group(1)+address));Files.writeString(file,updated);s.execute(()->s.getCommands().performPrefixedCommand(s.createCommandSourceStack(),"geyser reload"));return "{\"ok\":true,\"reloaded\":true}";}catch(IOException e){return error("Не удалось обновить конфиг Geyser");}}

    private static <T>T sync(MinecraftServer s,Callable<T> call)throws Exception{CompletableFuture<T> f=new CompletableFuture<>();s.execute(()->{try{f.complete(call.call());}catch(Throwable e){f.completeExceptionally(e);}});return f.get(10,TimeUnit.SECONDS);}
    private static Properties properties(String name){Properties p=new Properties();Path f=Paths.get(System.getProperty("user.dir"),name);if(Files.isRegularFile(f))try(InputStream in=Files.newInputStream(f)){p.load(in);}catch(IOException ignored){}return p;}
    private static void saveProperties(String name,Properties p){Path f=Paths.get(System.getProperty("user.dir"),name),t=f.resolveSibling(f.getFileName()+".panel-tmp");try{try(OutputStream out=Files.newOutputStream(t)){p.store(out,"BlockPanel settings");}try{Files.move(t,f,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(t,f,StandardCopyOption.REPLACE_EXISTING);}}catch(IOException e){throw new UncheckedIOException(e);}}
    private static int integerProperty(Properties p,String key,int def){try{return Integer.parseInt(p.getProperty(key));}catch(Exception e){return def;}}
    private static String modeEnum(String m){return switch(m){case "Выживание"->"SURVIVAL";case "Творческий"->"CREATIVE";case "Приключение"->"ADVENTURE";case "Наблюдатель"->"SPECTATOR";default->null;};}
    private static String modeRu(String m){return switch(m){case "CREATIVE"->"Творческий";case "ADVENTURE"->"Приключение";case "SPECTATOR"->"Наблюдатель";default->"Выживание";};}
    private static boolean validName(String n){return n!=null&&n.matches("\\.?[A-Za-z0-9_]{3,16}");}
    private static boolean validRole(String r){return Set.of("Игрок","Модератор","Администратор").contains(r);}
    private static String readBody(HttpExchange x)throws IOException{return new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);}
    private static String field(String b,String k){Matcher m=Pattern.compile("\\\""+Pattern.quote(k)+"\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"").matcher(b);return m.find()?m.group(1).replace("\\\"","\"").replace("\\\\","\\"):"";}
    private static int integer(String b,String k){Matcher m=Pattern.compile("\\\""+Pattern.quote(k)+"\\\"\\s*:\\s*(\\d+)").matcher(b);return m.find()?Integer.parseInt(m.group(1)):-1;}
    private static boolean bool(String b,String k){Matcher m=Pattern.compile("\\\""+Pattern.quote(k)+"\\\"\\s*:\\s*(true|false)",Pattern.CASE_INSENSITIVE).matcher(b);return m.find()&&Boolean.parseBoolean(m.group(1));}
    private static String esc(String s){return s==null?"":s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","");}
    private static String error(String e){return "{\"error\":\""+esc(e)+"\"}";}
    private static boolean authorized(HttpExchange x){return MessageDigest.isEqual(("Bearer "+password).getBytes(StandardCharsets.UTF_8),Objects.toString(x.getRequestHeaders().getFirst("Authorization"),"").getBytes(StandardCharsets.UTF_8));}
    private static void json(HttpExchange x,int code,String body)throws IOException{byte[] b=body.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");x.getResponseHeaders().set("Cache-Control","no-store");x.sendResponseHeaders(code,b.length);x.getResponseBody().write(b);}
}
