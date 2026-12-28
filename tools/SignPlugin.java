import com.yagay.common.sdk.plugin.hosted.YHostedBundle;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.zip.*;

/** Offline signer. Key and password are never uploaded or embedded in plugin sources. */
public final class SignPlugin {
    public static void main(String[] args)throws Exception{
        if(args.length!=5&&args.length!=6)throw new IllegalArgumentException("manifest dex output keystore alias [extras-directory]");
        String password=System.getenv("YPLUGIN_KEYSTORE_PASSWORD");
        if(password==null)throw new IllegalArgumentException("YPLUGIN_KEYSTORE_PASSWORD missing");
        char[] pass=password.toCharArray();
        KeyStore ks=KeyStore.getInstance("PKCS12");
        try(InputStream in=Files.newInputStream(Path.of(args[3]))){ks.load(in,pass);}
        PrivateKey key=(PrivateKey)ks.getKey(args[4],pass);
        java.util.Arrays.fill(pass,'\0');
        if(key==null)throw new GeneralSecurityException("private key unavailable");
        byte[] m=Files.readAllBytes(Path.of(args[0])), d=Files.readAllBytes(Path.of(args[1]));
        if(m.length>65536||d.length>YHostedBundle.MAX_DEX)throw new IOException("payload too large");
        String algorithm=switch(key.getAlgorithm()){case "RSA"->"SHA256withRSA";case "EC"->"SHA256withECDSA";default->throw new GeneralSecurityException("unsupported key");};
        java.util.Map<String,byte[]> extras=new java.util.TreeMap<>();
        if(args.length==6){
            Path root=Path.of(args[5]).toRealPath();
            try(var paths=Files.walk(root)){
                int total=0;
                for(Path path:paths.toArray(Path[]::new)){
                    if(Files.isSymbolicLink(path))throw new IOException("symlink is not a plugin asset");
                    if(Files.isDirectory(path))continue;
                    String name=root.relativize(path).toString().replace(File.separatorChar,'/');
                    long size=Files.size(path);
                    if(!YHostedBundle.validExtra(name)||size>YHostedBundle.MAX_EXTRA_ENTRY||
                        extras.size()>=YHostedBundle.MAX_EXTRA_COUNT||(total+=(int)size)>YHostedBundle.MAX_EXTRAS)
                        throw new IOException("invalid or oversized plugin asset");
                    extras.put(name,Files.readAllBytes(path));
                }
            }
        }
        Signature signer=Signature.getInstance(algorithm);signer.initSign(key);
        signer.update(YHostedBundle.signatureInput(m,d,extras));byte[] signed=signer.sign();
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(Path.of(args[2]),StandardOpenOption.CREATE_NEW))){
            var all=new java.util.TreeMap<>(extras);all.put("manifest.json",m);all.put("classes.dex",d);all.put("signature.sig",signed);
            for(var e:all.entrySet()){
                zip.putNextEntry(new ZipEntry(e.getKey()));zip.write(e.getValue());zip.closeEntry();
            }
        }
        YHostedBundle.verify(Path.of(args[2]).toFile(),java.util.List.of(ks.getCertificate(args[4]).getPublicKey()));
    }
}
