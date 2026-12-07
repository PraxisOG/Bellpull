package dev.praxis.foldchat;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.file.*;
import java.io.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.*;

public final class InstallerTest {
    public static void main(String[] args) throws Exception {
        byte[][] data = { new byte[1048576], new byte[131072] };
        String[] hashes=new String[2]; long[] sizes=new long[2];
        for(int i=0;i<2;i++){
            new Random(i).nextBytes(data[i]); sizes[i]=data[i].length;
            hashes[i]=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data[i]));
        }
        for(String scenario:new String[]{"success","resume","range-ignored","wrong-range","corrupt"}){
            Path dir=Files.createTempDirectory("foldchat-install-test");
            HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            AtomicBoolean corrupt=new AtomicBoolean(scenario.equals("corrupt")), sawRange=new AtomicBoolean();
            server.createContext("/",exchange->{
                int i=exchange.getRequestURI().getPath().contains("00001-of")?0:1;
                byte[] bytes=data[i].clone(); if(corrupt.get() && i==1) bytes[0]^=1;
                String range=exchange.getRequestHeaders().getFirst("Range");
                int start=0,code=200;
                if(range!=null) {
                    sawRange.set(true);
                    if(!scenario.equals("range-ignored")){
                        start=Integer.parseInt(range.substring(6,range.length()-1)); code=206;
                        int announced=scenario.equals("wrong-range")?0:start;
                        exchange.getResponseHeaders().add("Content-Range","bytes "+announced+"-"+(bytes.length-1)+"/"+bytes.length);
                    }
                }
                exchange.sendResponseHeaders(code,bytes.length-start);
                try(OutputStream out=exchange.getResponseBody()){out.write(bytes,start,bytes.length-start);}
                catch(IOException disconnected) { /* pause or rejected range */ }
            });
            server.start();
            try {
                ModelFiles f=new ModelFiles(dir.toFile(),"http://127.0.0.1:"+server.getAddress().getPort()+"/",sizes,hashes);
                if(Set.of("resume","range-ignored","wrong-range").contains(scenario)){
                    try { f.install((s,n)->{if(s.startsWith("Downloading")&&n>0) throw new InterruptedIOException("pause");});
                        throw new AssertionError("pause missed");
                    } catch(InterruptedIOException expected) {}
                    if(f.ready() || f.shard(0).exists() || f.part(0).length()==0) throw new AssertionError("invalid partial state");
                }
                try { f.install((s,n)->{}); }
                catch(IOException e){
                    if(scenario.equals("corrupt")){
                        if(f.ready()||!f.shard(0).exists()||f.part(1).exists()) throw new AssertionError("invalid checksum recovery");
                        corrupt.set(false); f.install((s,n)->{});
                    } else if(scenario.equals("wrong-range")){
                        if(f.shard(0).exists() || !e.getMessage().contains("unexpected byte range")) throw e;
                        System.out.println(scenario+" passed"); continue;
                    } else throw e;
                }
                if(!f.ready()) throw new AssertionError("incomplete");
                for(int i=0;i<2;i++) if(!Arrays.equals(Files.readAllBytes(f.shard(i).toPath()),data[i])) throw new AssertionError("bad content");
                if(Set.of("resume","range-ignored").contains(scenario)&&!sawRange.get()) throw new AssertionError("restart discarded progress");
                System.out.println(scenario+" passed");
            } finally {
                server.stop(0);
                try(var paths=Files.list(dir)){for(Path p:paths.toList()) Files.delete(p);}
                Files.delete(dir);
            }
        }
    }
}
