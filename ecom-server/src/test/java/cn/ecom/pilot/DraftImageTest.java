package cn.ecom.pilot;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DraftImageTest {
    String data(int w) throws IOException {
        var out=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w,300,BufferedImage.TYPE_INT_RGB),"png",out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
    @Test void checksTheFileAndDimensionsBeforeApproval() throws Exception {
        assertThatThrownBy(()->DraftImage.check("YWJj")).hasMessageContaining("图片");
        assertThatThrownBy(()->DraftImage.check(data(299))).hasMessageContaining("300");
        var image=DraftImage.check(data(300));
        assertThat(image.type()).isEqualTo("png");
        assertThat(image.multipart("part").prefix()).contains("MAIN_IMAGE","image/png");
    }
}
