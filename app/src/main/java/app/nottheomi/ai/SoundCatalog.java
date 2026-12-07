package app.nottheomi.ai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Metadata for original-recording assets, never dialogue to synthesize with TTS. */
final class SoundCatalog {
    static final class Item {
        final String id;
        final String title;
        final String category;
        /** Compatibility field containing attribution, NOT text for TTS. */
        final String text;
        final String source;
        final String asset;

        private Item(String id, String title, String source, String category) {
            this.id = id;
            this.title = title;
            this.category = category;
            this.text = source;
            this.source = source;
            this.asset = "soundboard/" + id + ".wav";
        }

        /** No item uses the old procedural-effect renderer; all are asset clips. */
        boolean effect() { return false; }
    }

    static final List<Item> ITEMS = Collections.unmodifiableList(Arrays.asList(
            new Item("hello_there", "Hello there", "Star Wars · Obi-Wan", "Movie clips"),
            new Item("ill_be_back", "I’ll be back", "The Terminator", "Movie clips"),
            new Item("inconceivable", "Inconceivable", "The Princess Bride", "Movie clips"),
            new Item("sparta", "This is Sparta", "300", "Movie clips"),
            new Item("no_god", "No, God, please no", "The Office · Michael Scott", "TV clips"),
            new Item("doh", "D’oh", "The Simpsons · Homer", "TV clips"),
            new Item("wilhelm", "Wilhelm scream", "Classic cinema", "Sound effects"),
            new Item("lightsaber", "Lightsaber ignition", "Star Wars", "Sound effects"),
            new Item("sheeeit", "Sheeiiiiit", "The Wire · Clay Davis", "TV clips"),
            new Item("thats_what_she_said", "That’s what she said", "The Office · Michael Scott", "TV clips"),
            new Item("vindication", "Vindication!", "Brooklyn Nine-Nine · Captain Holt", "TV clips"),
            new Item("hot_damn", "Hot damn!", "Brooklyn Nine-Nine · Captain Holt", "TV clips"),
            new Item("how_you_doin", "How you doin’?", "Friends · Joey", "TV clips"),
            new Item("pivot", "Pivot!", "Friends · Ross", "TV clips"),
            new Item("very_nice", "Very nice!", "Borat", "Movie clips"),
            new Item("great_success", "Great success!", "Borat", "Movie clips"),
            new Item("escalated_quickly", "That escalated quickly", "Anchorman · Ron Burgundy", "Movie clips"),
            new Item("theres_a_chance", "So you’re telling me there’s a chance", "Dumb and Dumber · Lloyd", "Movie clips"),
            new Item("flesh_wound", "Just a flesh wound", "Monty Python and the Holy Grail", "Movie clips"),
            new Item("turntables", "How the turntables", "The Office · Michael Scott", "TV clips"),
            new Item("emotional_damage", "Emotional damage!", "Steven He · YouTube", "Internet memes"),
            new Item("what_the_dog_doin", "What the dog doin’?", "Tony Baker · Vine", "Internet memes"),
            new Item("bruh", "Bruh", "Headgraphix · Vine meme", "Internet memes"),
            new Item("vine_boom", "Vine boom", "Viral impact sound", "Internet memes"),
            new Item("our_table_its_broken", "Our table! It’s broken!", "AFV home-video meme", "Internet memes"),
            new Item("look_at_all_those_chickens", "Look at all those chickens", "Viral home-video meme", "Internet memes"),
            new Item("road_work_ahead", "Road work ahead?", "Drew Gooden · Vine", "Internet memes"),
            new Item("its_wednesday_my_dudes", "It is Wednesday, my dudes", "Jimmy Here · Vine", "Internet memes"),
            new Item("deez_nuts_got_em", "Deez nuts!", "WelvenDaGreat · viral prank", "Internet memes"),
            new Item("damn_daniel", "Damn, Daniel!", "Joshua Holz · Daniel Lara", "Internet memes"),
            new Item("not_that_guy", "You’re not that guy, pal", "Viral store-confrontation meme", "Internet memes"),
            new Item("eddy_wally_wow", "Wow!", "Eddy Wally · YouTube", "Internet memes"),
            new Item("why_you_running", "Why are you running?", "Pretty Liars · viral movie meme", "Internet memes"),
            new Item("wait_a_minute_who_are_you", "Wait a minute—who are you?", "You On Kazoo · viral VHS meme", "Internet memes"),
            new Item("i_like_turtles", "I like turtles", "Jonathon Ware · viral news interview", "Internet memes"),
            new Item("and_they_were_roommates", "And they were roommates", "Matt Sukkar · Vine", "Internet memes")
    ));

    private SoundCatalog() {}

    /** Exact stable-ID lookup; absent IDs (including null) return null. */
    static Item find(String id) {
        for (Item item : ITEMS) {
            if (item.id.equals(id)) return item;
        }
        return null;
    }

    /** Case-insensitive title/source/ID/category search, preserving catalog order.
     * Null, empty or "All" category means no category filter. Results are immutable.
     */
    static List<Item> search(String query, String category) {
        String needle = normalize(query);
        String filter = normalize(category);
        List<Item> result = new ArrayList<>();
        for (Item item : ITEMS) {
            if (!filter.isEmpty() && !filter.equals("all")
                    && !normalize(item.category).equals(filter)) continue;
            if (needle.isEmpty() || normalize(item.title).contains(needle)
                    || normalize(item.source).contains(needle)
                    || normalize(item.id).contains(needle)
                    || normalize(item.category).contains(needle)) {
                result.add(item);
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
