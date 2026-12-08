import com.android.apksig.ApkVerifier;
import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.util.Arrays;

/** Verify APK signature and compare the complete signer certificate to our keystore. */
class VerifyApkSigning {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("APK and keystore paths required");
        KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
        try (FileInputStream input = new FileInputStream(args[1])) { keys.load(input, "android".toCharArray()); }
        byte[] expected = keys.getCertificate("androiddebugkey").getEncoded();
        ApkVerifier.Result result = new ApkVerifier.Builder(new File(args[0])).build().verify();
        if (!result.isVerified() || result.getSignerCertificates().size() != 1
                || !Arrays.equals(expected, result.getSignerCertificates().get(0).getEncoded()))
            throw new IllegalStateException("APK signature is invalid or does not match the expected signing certificate");
        System.out.println("APK signature valid; complete signing certificate matches keystore");
    }
}
