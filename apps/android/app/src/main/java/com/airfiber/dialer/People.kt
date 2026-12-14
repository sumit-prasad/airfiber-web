package com.airfiber.dialer

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.provider.ContactsContract
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject

data class PhoneContact(
    val name: String,
    val number: String,
    val digits: String,
    val photoUri: String?,
    val largePhotoUri: String?,
    val label: String?,
)

data class PersonRow(
    val title: String,
    val subtitle: String,
    val number: String,
    val name: String?,
    val photoUri: String?,
    val missed: Boolean = false,
    val direction: String? = null,
    val favorite: Boolean = false,
    val showFavorite: Boolean = true,
)

data class FavoriteEntry(
    val number: String,
    val name: String,
    val photoUri: String?,
)

object Avatars {
    private val colors = intArrayOf(
        0xFF2F6F4E.toInt(),
        0xFF2E6A86.toInt(),
        0xFF5C5486.toInt(),
        0xFF8A5A3C.toInt(),
        0xFF2F6E68.toInt(),
        0xFF864E63.toInt(),
    )

    fun color(seed: String): Int = colors[(seed.lowercase().hashCode() and Int.MAX_VALUE) % colors.size]
}

object ContactsDirectory {
    fun load(context: Context): List<PhoneContact> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val seen = HashSet<String>()
        val result = ArrayList<PhoneContact>()
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
                    ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.LABEL,
                ),
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE NOCASE ASC",
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val photoIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)
                val largePhotoIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_URI)
                val typeIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                val labelIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
                if (numberIndex < 0) return emptyList()
                while (cursor.moveToNext()) {
                    val number = cursor.getString(numberIndex)?.trim().orEmpty()
                    if (number.isEmpty()) continue
                    val name = if (nameIndex < 0) {
                        number
                    } else {
                        cursor.getString(nameIndex)?.trim().orEmpty().ifEmpty { number }
                    }
                    val digits = digits(number)
                    if (!seen.add(name.lowercase() + "|" + digits)) continue
                    val type = if (typeIndex < 0) {
                        ContactsContract.CommonDataKinds.Phone.TYPE_OTHER
                    } else {
                        cursor.getInt(typeIndex)
                    }
                    val custom = if (labelIndex < 0) null else cursor.getString(labelIndex)
                    val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, type, custom)
                        ?.toString()
                        ?.trim()
                        ?.ifEmpty { null }
                    val photo = if (photoIndex < 0) null else cursor.getString(photoIndex)?.trim()?.ifEmpty { null }
                    val largePhoto = if (largePhotoIndex < 0) null else cursor.getString(largePhotoIndex)?.trim()?.ifEmpty { null }
                    result.add(PhoneContact(name, number, digits, photo, largePhoto ?: photo, label))
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        }
        return result
    }

    fun search(contacts: List<PhoneContact>, query: String, limit: Int): List<PhoneContact> {
        val raw = query.trim()
        if (raw.isEmpty() || limit <= 0) return emptyList()
        val letters = raw.lowercase()
        val hasLetter = letters.any { it.isLetter() }
        val needle = digits(raw)
        val scored = ArrayList<Pair<Int, PhoneContact>>(minOf(contacts.size, 32))
        for (contact in contacts) {
            var score = -1
            if (hasLetter) {
                val name = contact.name.lowercase()
                score = when {
                    name.startsWith(letters) -> 100
                    name.split(' ').any { it.startsWith(letters) } -> 80
                    name.contains(letters) -> 50
                    else -> -1
                }
            }
            if (needle.length >= 2) {
                val numberScore = when {
                    contact.digits.endsWith(needle) -> 90
                    contact.digits.contains(needle) -> 55
                    else -> -1
                }
                if (numberScore > score) score = numberScore
            }
            if (score >= 0) scored.add(score to contact)
        }
        scored.sortByDescending { it.first }
        return scored.take(limit).map { it.second }
    }

    fun find(contacts: List<PhoneContact>, number: String): PhoneContact? {
        val needle = digits(number)
        if (needle.length < 4) return null
        val tail = needle.takeLast(10)
        return contacts.firstOrNull { contact ->
            val candidate = contact.digits
            candidate.length >= 4 && (candidate.endsWith(tail) || tail.endsWith(candidate.takeLast(minOf(10, candidate.length))))
        }
    }

    fun digits(value: String): String = buildString {
        value.forEach { if (it.isDigit()) append(it) }
    }

    fun normalize(value: String): String {
        val numeric = digits(value)
        if (numeric.isEmpty()) return value.trim()
        return if (numeric.length > 10) numeric.takeLast(10) else numeric
    }
}

class FavoritesStore(private val prefs: SharedPreferences) {
    private var cache: List<FavoriteEntry>? = null

    fun list(): List<FavoriteEntry> = cache ?: read().also { cache = it }

    fun isFavorite(number: String): Boolean {
        val key = ContactsDirectory.normalize(number)
        return list().any { ContactsDirectory.normalize(it.number) == key }
    }

    fun toggle(number: String, name: String, photoUri: String?): Boolean {
        val key = ContactsDirectory.normalize(number)
        val current = list().toMutableList()
        val index = current.indexOfFirst { ContactsDirectory.normalize(it.number) == key }
        val favorite = if (index >= 0) {
            current.removeAt(index)
            false
        } else {
            current.add(0, FavoriteEntry(number, name, photoUri))
            while (current.size > 40) current.removeAt(current.lastIndex)
            true
        }
        write(current)
        return favorite
    }

    private fun read(): List<FavoriteEntry> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val number = item.optString("number").trim()
                    if (number.isEmpty()) continue
                    add(
                        FavoriteEntry(
                            number = number,
                            name = item.optString("name").trim(),
                            photoUri = item.optString("photo").trim().ifEmpty { null },
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun write(items: List<FavoriteEntry>) {
        cache = items
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("number", item.number)
                    .put("name", item.name)
                    .put("photo", item.photoUri.orEmpty()),
            )
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    private companion object {
        const val KEY = "favorites"
    }
}

object PersonBinder {
    fun bindAvatar(photo: ImageView, letter: TextView, name: String, photoUri: String?) {
        val glyph = name.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString()
        letter.backgroundTintList = ColorStateList.valueOf(Avatars.color(name))
        if (glyph == null) {
            letter.text = ""
            letter.gravity = Gravity.CENTER
            val icon = ContextCompat.getDrawable(letter.context, R.drawable.ic_person)?.mutate()
            if (icon != null) {
                icon.setTint(0xFFFFFFFF.toInt())
                val size = (letter.textSize * 0.72f).toInt().coerceAtLeast(1)
                icon.setBounds(0, 0, size, size)
                letter.setCompoundDrawables(null, icon, null, null)
            }
        } else {
            letter.text = glyph
            letter.setCompoundDrawables(null, null, null, null)
        }
        if (photoUri.isNullOrBlank()) {
            photo.setImageDrawable(null)
            photo.visibility = View.GONE
            letter.visibility = View.VISIBLE
            return
        }
        try {
            photo.setImageURI(Uri.parse(photoUri))
        } catch (_: Exception) {
            photo.setImageDrawable(null)
        }
        if (photo.drawable == null) {
            photo.visibility = View.GONE
            letter.visibility = View.VISIBLE
        } else {
            photo.visibility = View.VISIBLE
            letter.visibility = View.GONE
        }
    }

    fun bind(
        view: View,
        row: PersonRow,
        onOpen: (PersonRow) -> Unit,
        onCall: (PersonRow) -> Unit,
        onFavorite: ((PersonRow) -> Unit)?,
    ) {
        val photo = view.findViewById<ImageView>(R.id.personPhoto)
        val letter = view.findViewById<TextView>(R.id.personLetter)
        val badgeWrap = view.findViewById<View>(R.id.personBadgeWrap)
        val badge = view.findViewById<ImageView>(R.id.personBadge)
        val title = view.findViewById<TextView>(R.id.personTitle)
        val subtitle = view.findViewById<TextView>(R.id.personSubtitle)
        val favorite = view.findViewById<ImageButton>(R.id.personFavorite)
        val call = view.findViewById<ImageButton>(R.id.personCall)
        bindAvatar(photo, letter, row.title, row.photoUri)
        title.text = row.title
        title.setTextColor(ContextCompat.getColor(view.context, if (row.missed) R.color.missed else R.color.text))
        subtitle.text = row.subtitle
        val icon = when {
            row.missed -> R.drawable.ic_missed
            row.direction == "incoming" -> R.drawable.ic_incoming
            row.direction == "outgoing" -> R.drawable.ic_outgoing
            else -> 0
        }
        if (icon == 0) {
            badgeWrap.visibility = View.GONE
        } else {
            badgeWrap.visibility = View.VISIBLE
            badge.setImageResource(icon)
            val tint = when {
                row.missed -> R.color.missed
                row.direction == "incoming" -> R.color.accent
                else -> R.color.text_muted
            }
            badge.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(view.context, tint))
        }
        if (onFavorite == null || !row.showFavorite) {
            favorite.visibility = View.GONE
        } else {
            favorite.visibility = View.VISIBLE
            favorite.setImageResource(if (row.favorite) R.drawable.ic_star_filled else R.drawable.ic_star)
            favorite.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(view.context, if (row.favorite) R.color.accent else R.color.text_faint),
            )
            favorite.contentDescription = view.context.getString(
                if (row.favorite) R.string.remove_favorite else R.string.add_favorite,
            )
            favorite.setOnClickListener { onFavorite(row) }
        }
        call.contentDescription = view.context.getString(R.string.call_name, row.title)
        call.setOnClickListener { onCall(row) }
        view.setOnClickListener { onOpen(row) }
    }
}

class PeopleAdapter(
    private val onOpen: (PersonRow) -> Unit,
    private val onCall: (PersonRow) -> Unit,
    private val onFavorite: ((PersonRow) -> Unit)?,
) : RecyclerView.Adapter<PeopleAdapter.Holder>() {
    private var rows: List<PersonRow> = emptyList()

    fun submit(next: List<PersonRow>) {
        if (next == rows) return
        rows = next
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_person, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        PersonBinder.bind(holder.itemView, rows[position], onOpen, onCall, onFavorite)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.itemView.findViewById<ImageView>(R.id.personPhoto).setImageDrawable(null)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view)
}
