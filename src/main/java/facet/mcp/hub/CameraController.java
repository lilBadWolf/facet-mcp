package facet.mcp.hub;

import facet.mcp.tools.CameraTool;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The app's own look: POST /cameras/look?client=&room= with what its webcam sees (a JPEG). Answers who
 * is in the room, by every camera in it, and another camera's picture when that one sees better
 * (own: false). Like camera_look, which any Facet may call, it needs no admin key.
 */
@RestController
public class CameraController {

    private final CameraTool cameras;

    public CameraController(CameraTool cameras) { this.cameras = cameras; }

    @PostMapping(value = "/cameras/look", consumes = {MediaType.IMAGE_JPEG_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE})
    public ResponseEntity<Object> look(@RequestBody byte[] jpeg, @RequestParam String client, @RequestParam(required = false) String room) {
        if (jpeg.length > 6 * 1024 * 1024 || client.isBlank()) return ResponseEntity.badRequest().build();
        return ResponseEntity.ok(cameras.look(jpeg, client.trim(), room));
    }
}
