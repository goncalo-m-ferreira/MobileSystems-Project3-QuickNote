package pt.goncalomferreira.quicknote.network

import com.google.gson.TypeAdapter
import com.google.gson.annotations.JsonAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import pt.goncalomferreira.quicknote.model.NoteLocationChange

@JsonAdapter(NoteRequestAdapter::class)
data class NoteRequest(
    val title: String,
    val content: String,
    val location: NoteLocationChange = NoteLocationChange.Unchanged,
)

internal class NoteRequestAdapter : TypeAdapter<NoteRequest>() {
    override fun write(out: JsonWriter, request: NoteRequest) {
        out.beginObject()
        out.name("title").value(request.title)
        out.name("content").value(request.content)
        when (val change = request.location) {
            NoteLocationChange.Unchanged -> Unit
            NoteLocationChange.Removed -> {
                val previous = out.serializeNulls
                out.serializeNulls = true
                try {
                    out.name("location").nullValue()
                } finally {
                    out.serializeNulls = previous
                }
            }
            is NoteLocationChange.Replaced -> {
                out.name("location").beginObject()
                out.name("latitude").value(change.location.latitude)
                out.name("longitude").value(change.location.longitude)
                change.location.address?.let { out.name("address").value(it) }
                out.endObject()
            }
        }
        out.endObject()
    }

    override fun read(input: JsonReader): NoteRequest =
        throw UnsupportedOperationException("NoteRequest is write-only.")
}
