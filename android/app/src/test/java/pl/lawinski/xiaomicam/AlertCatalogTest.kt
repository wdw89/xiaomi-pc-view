package pl.lawinski.xiaomicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlertCatalogTest {
    @Test
    fun mapsEventsFromPublicMiotSpec() {
        val spec = """
            {"spec":{"available":true},"services":[
              {"iid":2,"properties":[{"iid":10,"type":"ptz-camera"}],"events":[]},
              {"iid":8,"events":[
                {"iid":7,"type":"detected-babycry-event"},
                {"iid":10,"type":"object-motion"},
                {"iid":2,"type":"someone-appeared"},
                {"iid":11,"type":"louder-sound"},
                {"iid":6,"type":"pet-appeared"},
                {"iid":12,"type":"detected-people-number"}
              ]}
            ]}
        """.trimIndent()
        val events = AlertCatalog.parseAutoEvents(spec)!!
        assertEquals(AlertKind.BabyCry, events[8 to 7])
        assertEquals(AlertKind.Motion, events[8 to 10])
        assertEquals(AlertKind.Person, events[8 to 2])
        assertEquals(AlertKind.LoudSound, events[8 to 11])
        assertEquals(AlertKind.Pet, events[8 to 6])
        assertNull(events[8 to 12])
    }

    @Test
    fun unavailableSpecHasNoEvents() {
        assertNull(AlertCatalog.parseAutoEvents("""{"spec":{"available":false},"services":[]}"""))
    }
}
