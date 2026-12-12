package com.example.ember.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.ember.R
import com.example.ember.model.Playlist
import com.example.ember.util.ThumbnailLoadingDrawable

sealed class ProfilePlaylistItem {
    data class LikedSongs(val songCount: Int) : ProfilePlaylistItem()
    data class UserPlaylist(val playlist: Playlist, val colorIndex: Int) : ProfilePlaylistItem()
    object CreatePlaylist : ProfilePlaylistItem()
}

class ProfilePlaylistCardAdapter(
    private val onCardClick: (ProfilePlaylistItem) -> Unit,
    private val onPlayClick: (ProfilePlaylistItem) -> Unit
) : RecyclerView.Adapter<ProfilePlaylistCardAdapter.CardViewHolder>() {

    private val items = mutableListOf<ProfilePlaylistItem>()

    fun setItems(newItems: List<ProfilePlaylistItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_profile_playlist_card, parent, false)
        return CardViewHolder(view)
    }

    override fun onBindViewHolder(holder: CardViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class CardViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivArt: ImageView = itemView.findViewById(R.id.ivProfileCardArt)
        private val layoutLikedBg: View = itemView.findViewById(R.id.layoutProfileCardLikedBg)
        private val layoutCreateBg: View = itemView.findViewById(R.id.layoutProfileCardCreateBg)
        private val viewScrim: View = itemView.findViewById(R.id.viewProfileCardScrim)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvProfileCardTitle)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvProfileCardSubtitle)
        private val btnPlay: View = itemView.findViewById(R.id.btnProfileCardPlay)

        fun bind(item: ProfilePlaylistItem) {
            when (item) {
                is ProfilePlaylistItem.LikedSongs -> {
                    ivArt.visibility = View.GONE
                    layoutLikedBg.visibility = View.VISIBLE
                    layoutCreateBg.visibility = View.GONE
                    viewScrim.visibility = View.VISIBLE
                    btnPlay.visibility = View.VISIBLE
                    tvTitle.text = "Liked Songs"
                    tvSubtitle.text = formatSongCount(item.songCount)
                }

                is ProfilePlaylistItem.UserPlaylist -> {
                    layoutLikedBg.visibility = View.GONE
                    layoutCreateBg.visibility = View.GONE
                    viewScrim.visibility = View.VISIBLE
                    btnPlay.visibility = View.VISIBLE

                    val fallbackRes = if (item.colorIndex % 2 == 0) {
                        R.drawable.bg_playlist_chill_card
                    } else {
                        R.drawable.bg_playlist_workout_card
                    }
                    val coverUrl = item.playlist.coverUrl
                    ivArt.visibility = View.VISIBLE
                    if (coverUrl.isNotBlank()) {
                        ivArt.load(coverUrl) {
                            crossfade(true)
                            placeholder(ThumbnailLoadingDrawable(2.5f, 16f))
                            error(fallbackRes)
                        }
                    } else {
                        ivArt.setImageResource(fallbackRes)
                    }

                    tvTitle.text = item.playlist.name
                    tvSubtitle.text = formatSongCount(item.playlist.tracks.size)
                }

                is ProfilePlaylistItem.CreatePlaylist -> {
                    ivArt.visibility = View.GONE
                    layoutLikedBg.visibility = View.GONE
                    layoutCreateBg.visibility = View.VISIBLE
                    viewScrim.visibility = View.GONE
                    btnPlay.visibility = View.GONE
                    tvTitle.text = "New Playlist"
                    tvSubtitle.text = "Create custom mix"
                }
            }

            itemView.setOnClickListener { onCardClick(item) }
            btnPlay.setOnClickListener { onPlayClick(item) }
        }

        private fun formatSongCount(count: Int): String =
            if (count == 1) "1 Song" else "$count Songs"
    }
}
