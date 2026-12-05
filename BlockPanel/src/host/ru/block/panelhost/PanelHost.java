package ru.block.panelhost;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

public final class PanelHost {
    private static final Path ROOT=Paths.get(System.getProperty("user.dir")).toAbsolutePath();
    private static final String HTTP_BIND=System.getProperty("blockpanel.http.bind","0.0.0.0");
    private static final int HTTP_PORT=Integer.getInteger("blockpanel.http.port",8765), SERVER_API_PORT=Integer.getInteger("blockpanel.server.api.port",8766), GAME_PORT=Integer.getInteger("blockpanel.game.port",25565);
    private static final Path SETTINGS_FILE=ROOT.resolve("panel-settings.properties");
    private static final Path ACCOUNTS_FILE=ROOT.resolve("panel-accounts.properties");
    private static final Path PENDING_PLUGINS=ROOT.resolve("pending-plugins");
    private static final int MAX_PLUGIN_UPLOAD=100*1024*1024;
    private static final AtomicBoolean STARTING=new AtomicBoolean(false);
    private static final ConcurrentMap<String,String> CONVERSION=new ConcurrentHashMap<>();
    private static final ConcurrentMap<String,Session> SESSIONS=new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM=new SecureRandom();
    private static String password;

    private record Session(String username,String role,long expiresAt) {}

    public static void main(String[] args)throws Exception {
        password=readPassword();
        ensureSettings();
        ensureAccountsFile();
        HttpServer server=HttpServer.create(new InetSocketAddress(HTTP_BIND,HTTP_PORT),0);
        server.setExecutor(Executors.newCachedThreadPool(r->{Thread t=new Thread(r,"PanelHost-http");t.setDaemon(true);return t;}));
        server.createContext("/",PanelHost::handle);server.start();
        System.out.println("Панель запущена на порту "+HTTP_PORT+"; доступ только из домашней сети и Tailscale.");
        System.out.println("Для завершения панели нажмите Ctrl+C; игровой сервер не остановится.");
    }

    private static String readPassword()throws IOException {
        Path f=ROOT.resolve("Панель-пароль.txt");
        if(!Files.exists(f))throw new FileNotFoundException("Не найден файл "+f);
        Matcher m=Pattern.compile("(?m)^Пароль панели:\\s*(\\S+)").matcher(Files.readString(f,StandardCharsets.UTF_8));
        if(!m.find())throw new IOException("Не удалось прочитать пароль панели");return m.group(1).trim();
    }

    private static void ensureAccountsFile()throws IOException {
        if(!Files.exists(ACCOUNTS_FILE)) Files.createFile(ACCOUNTS_FILE);
    }

    private static Properties loadSettings(){
        Properties p=new Properties();
        if(Files.isRegularFile(SETTINGS_FILE))try(InputStream in=Files.newInputStream(SETTINGS_FILE)){p.load(in);}catch(IOException e){System.err.println("Не удалось прочитать настройки панели: "+e.getMessage());}
        p.putIfAbsent("java-host","dismissed-means.tun.ply.gg");
        p.putIfAbsent("bedrock-host","dismissed-wikipedia.tun.ply.gg");
        p.putIfAbsent("bedrock-port","19132");
        p.putIfAbsent("bedrock-advertise","147.185.221.180:31649");
        p.putIfAbsent("view-distance","8");
        p.putIfAbsent("simulation-distance","6");
        return p;
    }

    private static synchronized void saveSettings(Properties p)throws IOException {
        Path temp=SETTINGS_FILE.resolveSibling(SETTINGS_FILE.getFileName()+".tmp");
        try(OutputStream out=Files.newOutputStream(temp)){p.store(out,"BlockPanel settings");}
        try{Files.move(temp,SETTINGS_FILE,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
        catch(AtomicMoveNotSupportedException e){Files.move(temp,SETTINGS_FILE,StandardCopyOption.REPLACE_EXISTING);}
    }

    private static void ensureSettings()throws IOException {if(!Files.exists(SETTINGS_FILE))saveSettings(loadSettings());}

    private static void handle(HttpExchange x)throws IOException {
        try {
            if(!isAllowedRemote(x.getRemoteAddress().getAddress())){send(x,403,"{\"error\":\"Доступ разрешён только из домашней сети или Tailscale\"}","application/json; charset=utf-8");return;}
            String path=x.getRequestURI().getPath(), method=x.getRequestMethod();
            if(path.equals("/api/login")&&method.equals("POST")){login(x);return;}
            if(path.startsWith("/api/")){
                Session session=sessionFor(x);
                if(session==null){send(x,401,"{\"error\":\"Сессия завершилась. Войдите снова\"}","application/json; charset=utf-8");return;}
                if(path.equals("/api/logout")&&method.equals("POST")){String key=bearer(x);if(key!=null)SESSIONS.remove(key);send(x,200,"{\"ok\":true}","application/json; charset=utf-8");return;}
                if(path.equals("/api/session")&&method.equals("GET")){send(x,200,"{\"username\":\""+escape(session.username())+"\",\"role\":\""+session.role()+"\"}","application/json; charset=utf-8");return;}
                boolean owner=session.role().equals("owner");
                if((path.equals("/api/start")||path.equals("/api/stop")||path.equals("/api/stop/schedule")||path.equals("/api/stop/cancel")||path.equals("/api/settings/addresses")||path.equals("/api/accounts")||path.startsWith("/api/accounts/")||path.equals("/api/plugins")||path.equals("/api/plugins/upload"))&&!owner){forbidden(x);return;}
                if((path.equals("/api/role")||path.equals("/api/add"))&&!owner){forbidden(x);return;}
                if(path.equals("/api/runtime")&&method.equals("GET")){runtimeInfo(x);return;}
                if(path.equals("/api/runtime")&&method.equals("POST")){if(!owner){forbidden(x);return;}updateRuntime(x);return;}
                if(path.equals("/api/conversion/status")&&method.equals("GET")){conversionStatus(x);return;}
                if(path.equals("/api/conversion")&&method.equals("POST")){if(!owner){forbidden(x);return;}beginConversion(x);return;}
                if(path.equals("/api/status")&&method.equals("GET")){send(x,200,statusJson(),"application/json; charset=utf-8");return;}
                if(path.equals("/api/settings")&&method.equals("GET")){settings(x);return;}
                if(path.equals("/api/settings/addresses")&&method.equals("POST")){updateAddresses(x);return;}
                if(path.equals("/api/settings/chunks")&&method.equals("GET")){getChunks(x);return;}
                if(path.equals("/api/settings/chunks")&&method.equals("POST")){setChunks(x);return;}
                if(path.equals("/api/start")&&method.equals("POST")){startServer(x);return;}
                if(path.equals("/api/stop")&&method.equals("POST")){proxy(x,path);return;}
                if(path.equals("/api/stop/schedule")&&(method.equals("GET")||method.equals("POST"))){proxy(x,path);return;}
                if(path.equals("/api/stop/cancel")&&method.equals("POST")){proxy(x,path);return;}
                if(path.equals("/api/accounts")&&method.equals("GET")){listAccounts(x);return;}
                if(path.equals("/api/accounts")&&method.equals("POST")){createAccount(x);return;}
                if(path.startsWith("/api/accounts/")&&method.equals("DELETE")){deleteAccount(x,path.substring("/api/accounts/".length()));return;}
                if(path.equals("/api/plugins")&&method.equals("GET")){listPendingPlugins(x);return;}
                if(path.equals("/api/plugins/upload")&&method.equals("POST")){uploadPendingPlugin(x);return;}
                if(Set.of("/api/players","/api/role","/api/mode","/api/keep-inventory","/api/add").contains(path)){proxy(x,path);return;}
                send(x,404,"{\"error\":\"Не найдено\"}","application/json; charset=utf-8");return;
            }
            String name=path.equals("/")?"index.html":path.substring(1);
            if(!Set.of("index.html","app.js","styles.css").contains(name)){send(x,404,"Не найдено","text/plain; charset=utf-8");return;}
            Path f=ROOT.resolve("panel-ui").resolve(name);if(!Files.isRegularFile(f)){send(x,404,"Файл панели не найден","text/plain; charset=utf-8");return;}
            String type=name.endsWith(".js")?"application/javascript; charset=utf-8":name.endsWith(".css")?"text/css; charset=utf-8":"text/html; charset=utf-8";
            sendBytes(x,200,Files.readAllBytes(f),type);
        }catch(Exception e){System.err.println("Ошибка панели: "+e.getMessage());try{send(x,500,"{\"error\":\"Ошибка панели\"}","application/json; charset=utf-8");}catch(Exception ignored){}}
        finally{x.close();}
    }

    private static void login(HttpExchange x)throws IOException {
        String body=readBody(x),username=field(body,"username").trim(),pass=field(body,"password");
        boolean valid=false;String role="helper";
        if(username.equalsIgnoreCase("admin")){valid=same(pass,password);role="owner";username="admin";}
        else valid=verifyHelper(username,pass);
        if(!valid){send(x,401,"{\"error\":\"Неверное имя или пароль\"}","application/json; charset=utf-8");return;}
        byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        SESSIONS.put(token,new Session(username,role,System.currentTimeMillis()+12*60*60*1000L));
        send(x,200,"{\"token\":\""+token+"\",\"username\":\""+escape(username)+"\",\"role\":\""+role+"\"}","application/json; charset=utf-8");
    }

    private static boolean verifyHelper(String username,String password){
        Properties accounts=loadAccounts();String encoded=accounts.getProperty(accountKey(username));if(encoded==null)return false;
        String[] parts=encoded.split("\\$",2);if(parts.length!=2)return false;
        try{return MessageDigest.isEqual(Base64.getDecoder().decode(parts[1]),derive(password,Base64.getDecoder().decode(parts[0])));}catch(Exception e){return false;}
    }
    private static Properties loadAccounts(){Properties p=new Properties();if(Files.isRegularFile(ACCOUNTS_FILE))try(InputStream in=Files.newInputStream(ACCOUNTS_FILE)){p.load(in);}catch(IOException ignored){}return p;}
    private static String accountKey(String username){return Base64.getUrlEncoder().withoutPadding().encodeToString(username.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));}
    private static byte[] derive(String password,byte[] salt)throws GeneralSecurityException {PBEKeySpec spec=new PBEKeySpec(password.toCharArray(),salt,180000,256);try{return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();}finally{spec.clearPassword();}}

    private static void listAccounts(HttpExchange x)throws IOException {
        Properties p=loadAccounts();List<String> names=new ArrayList<>();
        for(String key:p.stringPropertyNames())try{names.add(new String(Base64.getUrlDecoder().decode(key),StandardCharsets.UTF_8));}catch(Exception ignored){}
        names.sort(String.CASE_INSENSITIVE_ORDER);
        send(x,200,"{\"accounts\":["+String.join(",",names.stream().map(n->"{\"username\":\""+escape(n)+"\",\"role\":\"helper\"}").toList())+"]}","application/json; charset=utf-8");
    }
    private static void createAccount(HttpExchange x)throws Exception {
        String body=readBody(x),username=field(body,"username").trim(),pass=field(body,"password");
        if(!username.matches("[A-Za-z0-9_.-]{3,24}")||username.equalsIgnoreCase("admin")){send(x,400,"{\"error\":\"Имя помощника: 3–24 латинских символа, цифры, точка, дефис или подчёркивание\"}","application/json; charset=utf-8");return;}
        if(pass.length()<12){send(x,400,"{\"error\":\"Пароль помощника должен быть не короче 12 символов\"}","application/json; charset=utf-8");return;}
        Properties p=loadAccounts();String key=accountKey(username);
        if(p.containsKey(key)){send(x,409,"{\"error\":\"Пользователь с таким именем уже есть\"}","application/json; charset=utf-8");return;}
        byte[] salt=new byte[16];RANDOM.nextBytes(salt);p.setProperty(key,Base64.getEncoder().encodeToString(salt)+"$"+Base64.getEncoder().encodeToString(derive(pass,salt)));
        saveAccounts(p);send(x,200,"{\"ok\":true}","application/json; charset=utf-8");
    }
    private static synchronized void saveAccounts(Properties p)throws IOException {try(OutputStream out=Files.newOutputStream(ACCOUNTS_FILE)){p.store(out,"BlockPanel helper accounts (PBKDF2 hashes)");}}
    private static void deleteAccount(HttpExchange x,String encodedName)throws IOException {
        String username=URLDecoder.decode(encodedName,StandardCharsets.UTF_8);
        if(username.equalsIgnoreCase("admin")){send(x,400,"{\"error\":\"Учётную запись владельца удалить нельзя\"}","application/json; charset=utf-8");return;}
        Properties p=loadAccounts();if(p.remove(accountKey(username))==null){send(x,404,"{\"error\":\"Учётная запись не найдена\"}","application/json; charset=utf-8");return;}
        saveAccounts(p);SESSIONS.entrySet().removeIf(e->e.getValue().username().equalsIgnoreCase(username));send(x,200,"{\"ok\":true}","application/json; charset=utf-8");
    }

    private static void settings(HttpExchange x)throws IOException {
        Properties p=loadSettings();String chunks="";
        if(portOpen(SERVER_API_PORT)){HttpURLConnection c=null;try{c=(HttpURLConnection)new URL("http://127.0.0.1:"+SERVER_API_PORT+"/api/settings/chunks").openConnection();c.setConnectTimeout(1000);c.setReadTimeout(1500);c.setRequestProperty("Authorization","Bearer "+password);try(InputStream in=c.getInputStream()){chunks=new String(in.readAllBytes(),StandardCharsets.UTF_8);}}catch(Exception ignored){}finally{if(c!=null)c.disconnect();}}
        if(chunks.isBlank()){Properties server=loadServerProperties();chunks="{\"viewDistance\":"+intProperty(server,"view-distance",intProperty(p,"view-distance",8))+",\"simulationDistance\":"+intProperty(server,"simulation-distance",intProperty(p,"simulation-distance",6))+"}";}
        send(x,200,"{\"javaHost\":\""+escape(p.getProperty("java-host"))+"\",\"bedrockHost\":\""+escape(p.getProperty("bedrock-host"))+"\",\"bedrockPort\":"+intProperty(p,"bedrock-port",19132)+",\"bedrockAdvertise\":\""+escape(p.getProperty("bedrock-advertise"))+"\",\"chunks\":"+chunks+"}","application/json; charset=utf-8");
    }
    private static void getChunks(HttpExchange x)throws IOException {
        if(portOpen(SERVER_API_PORT)){proxy(x,"/api/settings/chunks");return;}
        Properties p=loadServerProperties(),fallback=loadSettings();send(x,200,"{\"viewDistance\":"+intProperty(p,"view-distance",intProperty(fallback,"view-distance",8))+",\"simulationDistance\":"+intProperty(p,"simulation-distance",intProperty(fallback,"simulation-distance",6))+"}","application/json; charset=utf-8");
    }
    private static void setChunks(HttpExchange x)throws IOException {
        String body=readBody(x);int view=intField(body,"viewDistance"),simulation=intField(body,"simulationDistance");
        if(view<2||view>32||simulation<2||simulation>12){send(x,400,"{\"error\":\"Дальность видимости: 2–32; симуляции: 2–12\"}","application/json; charset=utf-8");return;}
        if(portOpen(SERVER_API_PORT)){proxy(x,"/api/settings/chunks",body);return;}
        Properties server=loadServerProperties();server.setProperty("view-distance",Integer.toString(view));server.setProperty("simulation-distance",Integer.toString(simulation));saveServerProperties(server);
        Properties panel=loadSettings();panel.setProperty("view-distance",Integer.toString(view));panel.setProperty("simulation-distance",Integer.toString(simulation));saveSettings(panel);
        send(x,200,"{\"ok\":true,\"pendingRestart\":"+portOpen(GAME_PORT)+",\"viewDistance\":"+view+",\"simulationDistance\":"+simulation+"}","application/json; charset=utf-8");
    }
    private static void runtimeInfo(HttpExchange x)throws IOException {
        Properties panel=loadSettings(),server=loadServerProperties();String running=runningPlatform();
        String selected=panel.getProperty("selected-runtime",running.isBlank()?"fabric":running);
        String world=panel.getProperty("selected-world",server.getProperty("level-name","world"));
        StringBuilder worlds=new StringBuilder("[");boolean first=true;
        try(DirectoryStream<Path> ds=Files.newDirectoryStream(ROOT)){for(Path d:ds){if(!Files.isDirectory(d,LinkOption.NOFOLLOW_LINKS)||!Files.isRegularFile(d.resolve("level.dat"),LinkOption.NOFOLLOW_LINKS))continue;String n=d.getFileName().toString();if(!n.matches("[A-Za-z0-9._-]{1,64}"))continue;if(!first)worlds.append(',');first=false;worlds.append("\"").append(escape(n)).append("\"");}}
        send(x,200,"{\"runtime\":\""+escape(selected)+"\",\"world\":\""+escape(world)+"\",\"runningRuntime\":\""+escape(running)+"\",\"runningWorld\":\""+escape(server.getProperty("level-name","world"))+"\",\"running\":"+portOpen(GAME_PORT)+",\"worlds\":"+worlds.append("]")+"}","application/json; charset=utf-8");
    }
    private static void updateRuntime(HttpExchange x)throws IOException {
        String body=readBody(x),runtime=field(body,"runtime"),world=field(body,"world");
        if(!Set.of("paper","fabric").contains(runtime)||!world.matches("[A-Za-z0-9._-]{1,64}")||!Files.isRegularFile(ROOT.resolve(world).resolve("level.dat"),LinkOption.NOFOLLOW_LINKS)){send(x,400,"{\"error\":\"Выбери существующий мир и Paper или Fabric\"}","application/json; charset=utf-8");return;}
        Properties panel=loadSettings();panel.setProperty("selected-runtime",runtime);panel.setProperty("selected-world",world);saveSettings(panel);
        boolean running=portOpen(GAME_PORT);if(!running){Properties server=loadServerProperties();server.setProperty("level-name",world);saveServerProperties(server);}
        send(x,200,"{\"ok\":true,\"pendingRestart\":"+running+",\"runtime\":\""+runtime+"\",\"world\":\""+world+"\"}","application/json; charset=utf-8");
    }
    private static String runningPlatform(){
        try{for(ProcessHandle h:ProcessHandle.allProcesses().toList()){ProcessHandle.Info info=h.info();String c=info.commandLine().orElse("");if(c.isBlank())c=String.join(" ",info.arguments().orElse(new String[0]));if(c.contains("fabric-server-launch.jar"))return "fabric";if(c.contains("paper.jar"))return "paper";}}catch(Exception ignored){}
        if(!portOpen(GAME_PORT))return "";
        try{Path ps=Paths.get(System.getenv().getOrDefault("WINDIR","C:\\Windows"),"System32","WindowsPowerShell","v1.0","powershell.exe");String query="$ErrorActionPreference='SilentlyContinue'; Get-CimInstance Win32_Process | Where-Object { $_.Name -eq 'java.exe' } | ForEach-Object { $_.CommandLine }";Process p=new ProcessBuilder(ps.toString(),"-NoProfile","-NonInteractive","-Command",query).redirectErrorStream(true).start();byte[] output=p.getInputStream().readNBytes(8192);if(!p.waitFor(4,TimeUnit.SECONDS)){p.destroyForcibly();return "";}String c=new String(output,StandardCharsets.UTF_8);if(c.contains("fabric-server-launch.jar"))return "fabric";if(c.contains("paper.jar"))return "paper";}catch(Exception ignored){}
        return "";
    }
    private static Properties loadServerProperties(){Properties p=new Properties();Path f=ROOT.resolve("server.properties");if(Files.isRegularFile(f))try(InputStream in=Files.newInputStream(f)){p.load(in);}catch(IOException e){System.err.println("Не удалось прочитать server.properties: "+e.getMessage());}return p;}
    private static synchronized void saveServerProperties(Properties p)throws IOException {Path f=ROOT.resolve("server.properties"),temp=f.resolveSibling("server.properties.panel.tmp");try(OutputStream out=Files.newOutputStream(temp)){p.store(out,"Minecraft server properties");}try{Files.move(temp,f,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(temp,f,StandardCopyOption.REPLACE_EXISTING);}}
    private static void updateAddresses(HttpExchange x)throws IOException {
        String body=readBody(x),javaHost=field(body,"javaHost").trim(),bedrockHost=field(body,"bedrockHost").trim(),advertise=field(body,"bedrockAdvertise").trim();int bedrockPort=intField(body,"bedrockPort");
        if(!validHost(javaHost)||!validHost(bedrockHost)||!validHostPort(advertise)||bedrockPort<1||bedrockPort>65535){send(x,400,"{\"error\":\"Проверьте адреса туннелей и порты\"}","application/json; charset=utf-8");return;}
        Properties p=loadSettings();
        if(portOpen(GAME_PORT)){
            String response=proxyBody("/api/settings/bedrock-advertise","{\"address\":\""+escape(advertise)+"\"}");
            if(response==null){send(x,503,"{\"error\":\"Geyser не смог обновить объявляемый Bedrock-адрес. Проверьте конфиг сервера\"}","application/json; charset=utf-8");return;}
        }else if(!updateGeyserAdvertisement(advertise)){send(x,503,"{\"error\":\"Не удалось обновить адрес Geyser в конфиге\"}","application/json; charset=utf-8");return;}
        p.setProperty("java-host",javaHost);p.setProperty("bedrock-host",bedrockHost);p.setProperty("bedrock-port",Integer.toString(bedrockPort));p.setProperty("bedrock-advertise",advertise);saveSettings(p);
        send(x,200,"{\"ok\":true}","application/json; charset=utf-8");
    }
    private static boolean validHost(String host){return host.length()<=253&&host.matches("(?i)[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?")&&!host.contains("..")&&!host.contains("/");}
    private static boolean validHostPort(String value){Matcher m=Pattern.compile("([A-Za-z0-9.-]+):(\\d{1,5})").matcher(value);if(!m.matches()||!validHost(m.group(1)))return false;try{int p=Integer.parseInt(m.group(2));return p>0&&p<=65535;}catch(NumberFormatException e){return false;}}
    private static boolean updateGeyserAdvertisement(String address){
        Path f=ROOT.resolve("plugins/Geyser-Spigot/config.yml");if(!Files.isRegularFile(f))return false;
        try{String s=Files.readString(f,StandardCharsets.UTF_8);Pattern pattern=Pattern.compile("(?m)^(\\s*advertise-addresses:\\s*\\R\\s*-\\s*)[^\\r\\n]+$");Matcher m=pattern.matcher(s);if(!m.find())return false;String replaced=m.replaceFirst(Matcher.quoteReplacement(m.group(1)+address));Files.writeString(f,replaced,StandardCharsets.UTF_8);return true;}catch(IOException e){return false;}
    }

    private static String statusJson(){
        Properties p=loadSettings();String addresses=String.join(",",lanAddresses().stream().map(a->"\""+escape(a)+"\"").toList());
        String tailscale=String.join(",",tailscaleAddresses().stream().map(a->"\""+escape(a)+"\"").toList());
        String failure=loadSettings().getProperty("operation-error","");
        return "{\"running\":"+portOpen(GAME_PORT)+",\"starting\":"+STARTING.get()+",\"runtime\":\""+escape(runningPlatform())+"\",\"managementReady\":"+portOpen(SERVER_API_PORT)+",\"operationError\":\""+escape(failure)+"\",\"addresses\":["+addresses+"],\"tailscaleAddresses\":["+tailscale+"],\"javaHost\":\""+escape(p.getProperty("java-host"))+"\",\"bedrockHost\":\""+escape(p.getProperty("bedrock-host"))+"\",\"bedrockPort\":"+intProperty(p,"bedrock-port",19132)+"}";
    }
    private static void startServer(HttpExchange x)throws IOException {
        String body=readBody(x),runtime=field(body,"runtime"),world=field(body,"world");
        Properties panel=loadSettings();if(runtime.isBlank())runtime=panel.getProperty("selected-runtime","fabric");if(world.isBlank())world=panel.getProperty("selected-world",loadServerProperties().getProperty("level-name","world"));
        if(!validTarget(runtime,world)){send(x,400,"{\"error\":\"Выбранный мир или тип сервера не найден\"}","application/json; charset=utf-8");return;}
        panel.setProperty("selected-runtime",runtime);panel.setProperty("selected-world",world);saveSettings(panel);
        if(!STARTING.compareAndSet(false,true)){send(x,409,"{\"error\":\"Сервер уже запускается или переключается\"}","application/json; charset=utf-8");return;}
        boolean switching=portOpen(GAME_PORT);String targetRuntime=runtime,targetWorld=world;Thread worker=new Thread(()->switchAndStart(targetRuntime,targetWorld),"PanelHost-switch");worker.setDaemon(true);worker.start();
        send(x,200,"{\"ok\":true,\"starting\":true,\"switching\":"+switching+"}","application/json; charset=utf-8");
    }

    private static boolean validTarget(String runtime,String world){return Set.of("paper","fabric").contains(runtime)&&world.matches("[A-Za-z0-9._-]{1,64}")&&Files.isRegularFile(ROOT.resolve(world).resolve("level.dat"),LinkOption.NOFOLLOW_LINKS);}
    private static void switchAndStart(String runtime,String world){
        try{
            if(portOpen(GAME_PORT)){
                String currentRuntime=runningPlatform(),currentWorld=loadServerProperties().getProperty("level-name","world");
                if(currentRuntime.isBlank())throw new IOException("Порт игрового сервера занят неизвестным процессом; панель не завершает его принудительно");
                if(currentRuntime.equals(runtime)&&currentWorld.equals(world)){STARTING.set(false);return;}
                if(proxyBody("/api/stop","{}") == null)throw new IOException("Нет связи с мостом сервера. Он не остановлен, чтобы сохранить мир");
                long deadline=System.currentTimeMillis()+120000;while(portOpen(GAME_PORT)&&System.currentTimeMillis()<deadline)Thread.sleep(500);
                if(portOpen(GAME_PORT))throw new IOException("Сервер не завершился за 2 минуты; новый запуск отменён");
            }
            launchSelected(runtime,world);
        }catch(Exception e){System.err.println("Переключение сервера не удалось: "+e.getMessage());Properties p=loadSettings();p.setProperty("operation-error",escape(e.getMessage()));try{saveSettings(p);}catch(IOException ignored){}STARTING.set(false);}
    }
    private static void launchSelected(String runtime,String world)throws IOException{
        if(!validTarget(runtime,world))throw new IOException("Сохранение или серверный файл не найден");
        Properties panel=loadSettings(),server=loadServerProperties();server.setProperty("level-name",world);server.setProperty("view-distance",panel.getProperty("view-distance",server.getProperty("view-distance","8")));server.setProperty("simulation-distance",panel.getProperty("simulation-distance",server.getProperty("simulation-distance","6")));saveServerProperties(server);
        Path bat=ROOT.resolve(runtime.equals("paper")?"Запустить Paper сервер.bat":"Запустить сервер.bat");if(!Files.isRegularFile(bat))throw new IOException("Файл запуска "+runtime+" не найден");
        String command="start \"Minecraft Server\" \""+bat+"\"";new ProcessBuilder("cmd.exe","/c",command).directory(ROOT.toFile()).start();
        Properties p=loadSettings();p.remove("operation-error");saveSettings(p);Thread watcher=new Thread(()->{long end=System.currentTimeMillis()+120000;try{while(System.currentTimeMillis()<end){if(portOpen(GAME_PORT)){Thread.sleep(2500);return;}Thread.sleep(1000);}System.err.println("Тайм-аут запуска "+runtime+" / "+world);Properties failed=loadSettings();failed.setProperty("operation-error","Сервер не открыл порт за 2 минуты. Проверьте журнал запуска.");saveSettings(failed);}catch(InterruptedException ignored){}catch(IOException ignored){}finally{STARTING.set(false);}},"PanelHost-start-watch");watcher.setDaemon(true);watcher.start();
    }

    private static void beginConversion(HttpExchange x)throws IOException{
        String source=field(readBody(x),"source");if(!source.matches("[A-Za-z0-9._-]{1,64}")||!Files.isRegularFile(ROOT.resolve(source).resolve("level.dat"),LinkOption.NOFOLLOW_LINKS)){send(x,400,"{\"error\":\"Выбери существующее сохранение\"}","application/json; charset=utf-8");return;}
        if(portOpen(GAME_PORT)||STARTING.get()){send(x,409,"{\"error\":\"Для копирования сохранения сначала штатно выключи игровой сервер\"}","application/json; charset=utf-8");return;}
        if(!STARTING.compareAndSet(false,true)){send(x,409,"{\"error\":\"Другая операция уже выполняется\"}","application/json; charset=utf-8");return;}
        String dest="paper-check-"+System.currentTimeMillis();CONVERSION.put("status","copying");CONVERSION.put("source",source);CONVERSION.put("world",dest);CONVERSION.put("message","Создаётся отдельная копия мира");
        Thread worker=new Thread(()->copyAndTest(source,dest),"PanelHost-paper-check");worker.setDaemon(true);worker.start();send(x,202,"{\"ok\":true,\"status\":\"copying\",\"world\":\""+dest+"\"}","application/json; charset=utf-8");
    }
    private static void copyAndTest(String source,String dest){
        try{
            Path from=ROOT.resolve(source).normalize(),to=ROOT.resolve(dest).normalize();if(!from.getParent().equals(ROOT)||!to.getParent().equals(ROOT)||!Files.isDirectory(from,LinkOption.NOFOLLOW_LINKS)||Files.exists(to,LinkOption.NOFOLLOW_LINKS))throw new IOException("Недопустимый путь или тестовая копия уже существует");
            Files.walkFileTree(from,new SimpleFileVisitor<>(){
                @Override public FileVisitResult preVisitDirectory(Path dir,java.nio.file.attribute.BasicFileAttributes attrs)throws IOException{if(attrs.isSymbolicLink())throw new IOException("Сохранение содержит символическую ссылку; копирование остановлено");Files.createDirectories(to.resolve(from.relativize(dir)));return FileVisitResult.CONTINUE;}
                @Override public FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attrs)throws IOException{String n=file.getFileName().toString();if(attrs.isSymbolicLink())throw new IOException("Сохранение содержит символическую ссылку; копирование остановлено");if(n.equalsIgnoreCase("session.lock")||n.equalsIgnoreCase("uid.dat"))return FileVisitResult.CONTINUE;Files.copy(file,to.resolve(from.relativize(file)),StandardCopyOption.COPY_ATTRIBUTES);return FileVisitResult.CONTINUE;}
            });
            Properties p=loadSettings();p.setProperty("selected-runtime","paper");p.setProperty("selected-world",dest);saveSettings(p);CONVERSION.put("status","starting");CONVERSION.put("message","Копия создана. Проверяется запуск на Paper; содержимое модов может отличаться.");launchSelected("paper",dest);
            long end=System.currentTimeMillis()+120000;while(System.currentTimeMillis()<end){if(portOpen(GAME_PORT)){CONVERSION.put("status","running");CONVERSION.put("message","Paper запущен на тестовой копии. Проверь блоки и измерения в игре; модовые данные автоматически не переносятся.");return;}Thread.sleep(1000);}
            CONVERSION.put("status","failed");CONVERSION.put("message","Paper не открыл игровой порт за 2 минуты. Исходное сохранение осталось нетронутым.");
        }catch(Exception e){CONVERSION.put("status","failed");CONVERSION.put("message","Проверка не запущена: "+escape(e.getMessage()));STARTING.set(false);}
    }
    private static void conversionStatus(HttpExchange x)throws IOException{String state=CONVERSION.getOrDefault("status","idle"),source=CONVERSION.getOrDefault("source",""),world=CONVERSION.getOrDefault("world",""),message=CONVERSION.getOrDefault("message","");send(x,200,"{\"status\":\""+escape(state)+"\",\"source\":\""+escape(source)+"\",\"world\":\""+escape(world)+"\",\"message\":\""+escape(message)+"\"}","application/json; charset=utf-8");}

    private static void proxy(HttpExchange x,String path)throws IOException {proxy(x,path,null);}
    private static void proxy(HttpExchange x,String path,String body)throws IOException {
        String requestBody=body==null?readBody(x):body;HttpURLConnection c=null;
        try{c=(HttpURLConnection)new URL("http://127.0.0.1:"+SERVER_API_PORT+path).openConnection();c.setConnectTimeout(1500);c.setReadTimeout(8000);c.setRequestMethod(x.getRequestMethod());c.setRequestProperty("Authorization","Bearer "+password);if(x.getRequestMethod().equals("POST")){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json; charset=utf-8");try(OutputStream out=c.getOutputStream()){out.write(requestBody.getBytes(StandardCharsets.UTF_8));}}int code=c.getResponseCode();InputStream in=code<400?c.getInputStream():c.getErrorStream();byte[] response=in==null?new byte[0]:in.readAllBytes();sendBytes(x,code,response,"application/json; charset=utf-8");}
        catch(Exception e){send(x,503,"{\"error\":\"API сервера недоступен. Проверьте, установлен ли Paper-плагин или Fabric-мост\"}","application/json; charset=utf-8");}finally{if(c!=null)c.disconnect();}
    }
    private static String proxyBody(String path,String body){HttpURLConnection c=null;try{c=(HttpURLConnection)new URL("http://127.0.0.1:"+SERVER_API_PORT+path).openConnection();c.setConnectTimeout(1500);c.setReadTimeout(8000);c.setRequestMethod("POST");c.setRequestProperty("Authorization","Bearer "+password);c.setRequestProperty("Content-Type","application/json; charset=utf-8");c.setDoOutput(true);try(OutputStream out=c.getOutputStream()){out.write(body.getBytes(StandardCharsets.UTF_8));}int code=c.getResponseCode();InputStream in=code<400?c.getInputStream():c.getErrorStream();String response=in==null?"":new String(in.readAllBytes(),StandardCharsets.UTF_8);return code<400&&response.contains("\"ok\":true")?response:null;}catch(Exception e){return null;}finally{if(c!=null)c.disconnect();}}

    private static void listPendingPlugins(HttpExchange x)throws IOException {
        Files.createDirectories(PENDING_PLUGINS);StringBuilder json=new StringBuilder("{\"files\":[");boolean first=true;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(PENDING_PLUGINS,"*.jar")){
            for(Path f:files){if(!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS))continue;if(!first)json.append(',');first=false;json.append("{\"name\":\"").append(escape(f.getFileName().toString())).append("\",\"size\":").append(Files.size(f)).append(",\"modified\":\"").append(Instant.ofEpochMilli(Files.getLastModifiedTime(f).toMillis())).append("\"}");}
        }
        send(x,200,json.append("]}").toString(),"application/json; charset=utf-8");
    }

    private static void uploadPendingPlugin(HttpExchange x)throws IOException {
        String contentType=x.getRequestHeaders().getFirst("Content-Type");
        Matcher bm=contentType==null?Pattern.compile("(?!)").matcher(""):Pattern.compile("(?i)multipart/form-data\\s*;\\s*boundary=(?:\"([^\"]+)\"|([^; ]+))").matcher(contentType);
        if(!bm.find()){send(x,400,"{\"error\":\"Нужна загрузка файла через форму панели\"}","application/json; charset=utf-8");return;}
        String boundary=bm.group(1)!=null?bm.group(1):bm.group(2);if(boundary.length()>200){send(x,400,"{\"error\":\"Некорректный запрос\"}","application/json; charset=utf-8");return;}
        long declared=-1;try{declared=Long.parseLong(x.getRequestHeaders().getFirst("Content-Length"));}catch(Exception ignored){}
        if(declared<0||declared>MAX_PLUGIN_UPLOAD+65536L){send(x,413,"{\"error\":\"Максимальный размер файла — 100 МБ\"}","application/json; charset=utf-8");return;}
        byte[] body=x.getRequestBody().readNBytes(MAX_PLUGIN_UPLOAD+65537);
        if(body.length>MAX_PLUGIN_UPLOAD+65536){send(x,413,"{\"error\":\"Максимальный размер файла — 100 МБ\"}","application/json; charset=utf-8");return;}
        String raw=new String(body,StandardCharsets.ISO_8859_1),delimiter="--"+boundary,originalName=null;byte[] fileBytes=null;
        for(String part:raw.split(Pattern.quote(delimiter))){int headerEnd=part.indexOf("\r\n\r\n");if(headerEnd<0)continue;String headers=part.substring(0,headerEnd);Matcher fm=Pattern.compile("(?i)content-disposition:[^\\r\\n]*\\bname=\"file\"[^\\r\\n]*\\bfilename=\"([^\"]*)\"").matcher(headers);if(!fm.find())continue;originalName=fm.group(1);int start=headerEnd+4,end=part.endsWith("\r\n")?part.length()-2:part.length();if(end<start)continue;fileBytes=part.substring(start,end).getBytes(StandardCharsets.ISO_8859_1);break;}
        if(originalName==null||fileBytes==null||fileBytes.length==0){send(x,400,"{\"error\":\"Файл не найден или он пустой\"}","application/json; charset=utf-8");return;}
        String base=originalName.replace('\\','/');base=base.substring(base.lastIndexOf('/')+1).trim();
        if(base.length()>180||!base.toLowerCase(Locale.ROOT).endsWith(".jar")){send(x,400,"{\"error\":\"Загружать можно только файлы .jar\"}","application/json; charset=utf-8");return;}
        if(fileBytes.length>MAX_PLUGIN_UPLOAD){send(x,413,"{\"error\":\"Максимальный размер файла — 100 МБ\"}","application/json; charset=utf-8");return;}
        String safe=base.replaceAll("[^A-Za-z0-9._-]","_");if(safe.isBlank()||safe.equalsIgnoreCase(".jar"))safe="plugin.jar";
        Files.createDirectories(PENDING_PLUGINS);Path target=PENDING_PLUGINS.resolve(System.currentTimeMillis()+"-"+UUID.randomUUID().toString().substring(0,8)+"-"+safe).normalize();
        if(!target.startsWith(PENDING_PLUGINS.normalize())){send(x,400,"{\"error\":\"Некорректное имя файла\"}","application/json; charset=utf-8");return;}
        try{Files.write(target,fileBytes,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);}catch(IOException e){send(x,500,"{\"error\":\"Не удалось сохранить файл ожидания\"}","application/json; charset=utf-8");return;}
        send(x,201,"{\"ok\":true,\"name\":\""+escape(target.getFileName().toString())+"\",\"size\":"+fileBytes.length+"}","application/json; charset=utf-8");
    }

    private static String readBody(HttpExchange x)throws IOException {long len=0;try{len=Long.parseLong(x.getRequestHeaders().getFirst("Content-Length"));}catch(Exception ignored){}if(len>8192)throw new IOException("Request too large");byte[] b=x.getRequestBody().readNBytes(8193);if(b.length>8192)throw new IOException("Request too large");return new String(b,StandardCharsets.UTF_8);}
    private static String field(String b,String key){Matcher m=Pattern.compile("\\\""+Pattern.quote(key)+"\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"").matcher(b);return m.find()?m.group(1).replace("\\\"","\"").replace("\\\\","\\"):"";}
    private static int intField(String body,String key){Matcher m=Pattern.compile("\\\""+Pattern.quote(key)+"\\\"\\s*:\\s*(\\d+)").matcher(body);if(!m.find())return -1;try{return Integer.parseInt(m.group(1));}catch(NumberFormatException e){return -1;}}
    private static int intProperty(Properties p,String key,int fallback){try{return Integer.parseInt(p.getProperty(key));}catch(Exception e){return fallback;}}
    private static String bearer(HttpExchange x){String h=x.getRequestHeaders().getFirst("Authorization");return h!=null&&h.startsWith("Bearer ")?h.substring(7):null;}
    private static Session sessionFor(HttpExchange x){String token=bearer(x);if(token==null)return null;Session s=SESSIONS.get(token);if(s==null)return null;if(s.expiresAt()<System.currentTimeMillis()){SESSIONS.remove(token);return null;}return s;}
    private static boolean same(String a,String b){if(a==null||b==null)return false;byte[] x=a.getBytes(StandardCharsets.UTF_8),y=b.getBytes(StandardCharsets.UTF_8);return MessageDigest.isEqual(x,y);}
    private static boolean portOpen(int port){try(Socket s=new Socket()){s.connect(new InetSocketAddress("127.0.0.1",port),400);return true;}catch(IOException e){return false;}}
    private static List<String> lanAddresses(){List<String> out=new ArrayList<>();try{Enumeration<NetworkInterface> nets=NetworkInterface.getNetworkInterfaces();while(nets.hasMoreElements()){NetworkInterface n=nets.nextElement();if(!n.isUp()||n.isLoopback())continue;for(InterfaceAddress ia:n.getInterfaceAddresses()){InetAddress a=ia.getAddress();if(a instanceof Inet4Address&&!a.isLoopbackAddress()&&isLanAddress(a)){String ip=a.getHostAddress();if(!out.contains(ip))out.add(ip);}}}}catch(SocketException ignored){}out.sort(Comparator.comparingInt(PanelHost::addressRank));return out;}
    private static List<String> tailscaleAddresses(){List<String> out=new ArrayList<>();try{Enumeration<NetworkInterface> nets=NetworkInterface.getNetworkInterfaces();while(nets.hasMoreElements()){NetworkInterface n=nets.nextElement();if(!n.isUp()||n.isLoopback())continue;for(InterfaceAddress ia:n.getInterfaceAddresses()){InetAddress a=ia.getAddress();byte[] b=ipv4(a);if(b!=null&&(b[0]&255)==100&&(b[1]&255)>=64&&(b[1]&255)<=127){String ip=a.getHostAddress();if(!out.contains(ip))out.add(ip);}}}}catch(SocketException ignored){}Collections.sort(out);return out;}
    private static int addressRank(String ip){if(ip.startsWith("192.168.68."))return 0;if(ip.startsWith("192.168."))return 1;if(ip.startsWith("10."))return 2;if(ip.startsWith("172."))return 3;return 4;}
    private static boolean isLanAddress(InetAddress a){byte[] b=ipv4(a);if(b==null)return false;int x=b[0]&255,y=b[1]&255;return x==10||(x==172&&y>=16&&y<=31)||(x==192&&y==168)||(x==169&&y==254);}
    private static boolean isAllowedRemote(InetAddress a){if(a.isLoopbackAddress()||isLanAddress(a))return true;byte[] b=ipv4(a);if(b==null)return false;int first=b[0]&255,second=b[1]&255;return first==100&&second>=64&&second<=127;}
    private static byte[] ipv4(InetAddress a){byte[] b=a.getAddress();if(b.length==4)return b;if(b.length==16&&b[0]==0&&b[1]==0&&b[2]==0&&b[3]==0&&b[4]==0&&b[5]==0&&b[6]==0&&b[7]==0&&b[8]==0&&b[9]==0&&b[10]==(byte)255&&b[11]==(byte)255)return Arrays.copyOfRange(b,12,16);return null;}
    private static String escape(String s){return s==null?"":s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","");}
    private static void forbidden(HttpExchange x)throws IOException {send(x,403,"{\"error\":\"Для этого действия нужны права владельца\"}","application/json; charset=utf-8");}
    private static void send(HttpExchange x,int code,String text,String type)throws IOException{sendBytes(x,code,text.getBytes(StandardCharsets.UTF_8),type);}
    private static void sendBytes(HttpExchange x,int code,byte[] b,String type)throws IOException{x.getResponseHeaders().set("Content-Type",type);x.getResponseHeaders().set("Cache-Control","no-store");x.getResponseHeaders().set("X-Content-Type-Options","nosniff");x.sendResponseHeaders(code,b.length);x.getResponseBody().write(b);}
}
