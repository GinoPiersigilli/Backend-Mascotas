package ar.org.refugio.animales;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import ar.org.refugio.animales.model.Animal;
import ar.org.refugio.animales.model.Especie;
import ar.org.refugio.animales.model.EstadoAnimal;
import ar.org.refugio.animales.model.Tamanio;
import ar.org.refugio.animales.repository.AnimalRepository;

import java.time.LocalDateTime;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Verifica el endpoint interno en lote GET /internal/animales?ids=... (ROLE_SERVICIO, ADR-30). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Tag("integration")
class AnimalInternoBatchTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private AnimalRepository repository;

    private static RequestPostProcessor conRol(String rol) {
        return jwt().jwt(j -> j.subject("u-" + rol))
                .authorities(new SimpleGrantedAuthority("ROLE_" + rol));
    }

    @BeforeEach
    void limpiar() {
        repository.deleteAll();
    }

    @Test
    void soloServicioAccedeAlLoteYRecibeSolicitudActivaId() throws Exception {
        Animal a1 = repository.saveAndFlush(new Animal("Luna", Especie.PERRO, 24, Tamanio.MEDIANO, null, true, true, false));
        Animal a2 = new Animal("Milo", Especie.GATO, 12, Tamanio.PEQUENIO, null, true, true, false);
        a2.cambiarEstadoPorProceso(EstadoAnimal.RESERVADO, LocalDateTime.of(2026, 6, 1, 10, 0), 77L);
        a2 = repository.saveAndFlush(a2);

        String ids = a1.getId() + "," + a2.getId();

        mvc.perform(get("/internal/animales").param("ids", ids).with(conRol("ADOPTANTE")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/internal/animales").param("ids", ids).with(conRol("COORDINADOR")))
                .andExpect(status().isForbidden());

        mvc.perform(get("/internal/animales").param("ids", ids).with(conRol("SERVICIO")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[?(@.id == " + a1.getId() + ")].estado").value("DISPONIBLE"))
                .andExpect(jsonPath("$[?(@.id == " + a2.getId() + ")].estado").value("RESERVADO"))
                .andExpect(jsonPath("$[?(@.id == " + a2.getId() + ")].solicitudActivaId").value(77));
    }
}
