package ru.block.panelfabric;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class PlayerSettings {
    private static final Path FILE=Paths.get(System.getProperty("user.dir"),"panel-players.properties");
    private static final Properties DATA=new Properties();
    static { load(); }
    private PlayerSettings() {}

    private static synchronized void load(){if(Files.isRegularFile(FILE))try(InputStream in=Files.newInputStream(FILE)){DATA.load(in);}catch(IOException e){System.err.println("BlockPanel: не удалось загрузить игроков: "+e.getMessage());}}
    static synchronized void save(){try{Path temp=FILE.resolveSibling(FILE.getFileName()+".tmp");try(OutputStream out=Files.newOutputStream(temp)){DATA.store(out,"Shared Paper/Fabric player settings");}try{Files.move(temp,FILE,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(temp,FILE,StandardCopyOption.REPLACE_EXISTING);}}catch(IOException e){throw new UncheckedIOException(e);}}
    static synchronized Set<String> ids(){Set<String> ids=new LinkedHashSet<>();for(String k:DATA.stringPropertyNames())if(k.startsWith("player.")&&k.endsWith(".name"))ids.add(k.substring(7,k.length()-5));return ids;}
    public static synchronized String get(String id,String field,String fallback){return DATA.getProperty("player."+id+"."+field,fallback);}
    static synchronized void set(String id,String field,String value){DATA.setProperty("player."+id+"."+field,value);save();}
    static synchronized Map<String,String> entries(String id){Map<String,String> out=new HashMap<>();String pre="player."+id+".";for(String key:DATA.stringPropertyNames())if(key.startsWith(pre))out.put(key.substring(pre.length()),DATA.getProperty(key));return out;}
    static synchronized String idByName(String name){for(String id:ids())if(name.equalsIgnoreCase(get(id,"name","")))return id;return null;}
    static synchronized void rename(String oldId,String newId,String name){if(oldId!=null&&oldId.equals(newId)){set(newId,"name",name);return;}Map<String,String> e=oldId==null?Map.of():entries(oldId);for(var pair:e.entrySet())DATA.setProperty("player."+newId+"."+pair.getKey(),pair.getValue());DATA.setProperty("player."+newId+".name",name);if(oldId!=null)for(String k:new ArrayList<>(DATA.stringPropertyNames()))if(k.startsWith("player."+oldId+"."))DATA.remove(k);save();}
    static synchronized String pendingId(String name){String id="pending-"+name.toLowerCase(Locale.ROOT);return DATA.containsKey("player."+id+".name")?id:null;}
    static synchronized void migratePending(String oldId,String newId,String name){rename(oldId,newId,name);}
}
