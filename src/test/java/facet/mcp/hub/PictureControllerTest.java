package facet.mcp.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.*;

class PictureControllerTest {

    @Test
    void fitsInsideTheScreenKeepingItsShape() {
        BufferedImage wide = new BufferedImage(960, 480, BufferedImage.TYPE_INT_RGB);
        BufferedImage f = PictureController.fit(wide, 460, 460);
        assertEquals(460, f.getWidth());
        assertEquals(230, f.getHeight());
        BufferedImage small = new BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB);
        assertEquals(300, PictureController.fit(small, 460, 460).getWidth(), "not blown up");
        assertEquals(480, PictureController.clamp(5000));
    }

    @Test
    void rgb565LittleEndian() {
        BufferedImage img = new BufferedImage(3, 1, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, 0xFF0000); img.setRGB(1, 0, 0x00FF00); img.setRGB(2, 0, 0x0000FF);
        byte[] b = PictureController.rgb565(img);
        assertArrayEquals(new byte[]{0x00, (byte) 0xF8, (byte) 0xE0, 0x07, 0x1F, 0x00}, b);
    }

    @Test
    void picksAPhotoFromTheBestMatch() throws Exception {
        var answer = new ObjectMapper().readTree("""
            {"query":{"pages":{
              "1":{"index":1,"title":"Duck","thumbnail":{"source":"https://upload.wikimedia.org/a.svg.png"}},
              "2":{"index":2,"title":"Mallard","thumbnail":{"source":"https://upload.wikimedia.org/m.jpg"}},
              "3":{"index":3,"title":"Duck soup"}}}}""");
        var f = PictureController.pick(answer);
        assertEquals("Mallard", f.title());
        assertNull(PictureController.pick(new ObjectMapper().readTree("{}")));
    }

    @Test
    void aPhotoFromTheArticleWhenItsLeadPictureIsALogo() throws Exception {
        var images = new ObjectMapper().readTree("""
            {"query":{"pages":{
              "-1":{"title":"File:Paris skyline.jpg","imageinfo":[{"mime":"image/jpeg","thumburl":"https://u/skyline.jpg"}]},
              "-2":{"title":"File:Eiffel Tower logo.svg","imageinfo":[{"mime":"image/svg+xml","thumburl":"https://u/logo.png"}]},
              "-3":{"title":"File:Tour Eiffel at night.jpg","imageinfo":[{"mime":"image/jpeg","thumburl":"https://u/tower.jpg"}]}}}}""");
        var f = PictureController.photo(images, "Eiffel Tower");
        assertEquals("https://u/tower.jpg", f.url());
        assertTrue(PictureController.drawing("https://x/Eiffel_Tower_logo.svg/500px-a.svg.png"));
    }

    @Test
    void gifsFromAGiphyAnswer() throws Exception {
        var answer = new ObjectMapper().readTree("""
            {"data":[
              {"title":"Happy Dance GIF by Cat","images":{"fixed_width":{"url":"https://media.giphy.com/a/200w.gif"},"fixed_height":{"url":"https://media.giphy.com/a/200.gif"}}},
              {"title":"No picture","images":{}}]}""");
        var small = PictureController.gifs(answer, false);
        assertEquals(1, small.size());
        assertEquals("https://media.giphy.com/a/200w.gif", small.get(0).url());
        assertEquals("Happy Dance", small.get(0).title());
        assertEquals("https://media.giphy.com/a/200.gif", PictureController.gifs(answer, true).get(0).url());
    }

    @Test
    void ratingAskedForElseTheServersOwn() {
        PictureController c = new PictureController("/nonexistent", "pg");
        assertEquals("pg-13", c.rating("PG-13"));
        assertEquals("g", c.rating(" g "));
        assertEquals("pg", c.rating("nc-17"), "not a GIPHY rating: the server's");
        assertEquals("pg", c.rating(null));
    }
}
