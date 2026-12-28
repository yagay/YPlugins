import com.yagay.common.sdk.plugin.hosted.YHostedBundle;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.zip.*;

/** Offline signer. Key and password are never uploaded or embedded in plugin sources. */
public final class SignPlugin {
    public static void main(String[] args)throws Exception{
        if(args.length!=5)throw new IllegalArgumentException("manifest dex output keystore alias");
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
        Signature signer=Signature.getInstance(algorithm);signer.initSign(key);
        signer.update(YHostedBundle.signatureInput(m,d));byte[] signed=signer.sign();
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(Path.of(args[2]),StandardOpenOption.CREATE_NEW))){
            for(var e:java.util.Map.of("manifest.json",m,"classes.dex",d,"signature.sig",signed).entrySet()){
                zip.putNextEntry(new ZipEntry(e.getKey()));zip.write(e.getValue());zip.closeEntry();
            }
        }
        YHostedBundle.verify(Path.of(args[2]).toFile(),java.util.List.of(ks.getCertificate(args[4]).getPublicKey()));
    }
}
