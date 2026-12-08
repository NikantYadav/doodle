package dev.frizz.tablet.debug

import android.content.Context
import dev.frizz.tablet.net.FrizzJson
import dev.frizz.tablet.net.Panel
import dev.frizz.tablet.net.PanelParsing
import kotlinx.serialization.json.jsonObject

/** Debug-only sample content for screenshots of the new screens. */
object DemoData {
    private fun p(s: String): Panel = PanelParsing.parse(FrizzJson.parseToJsonElement(s).jsonObject)!!

    val trip = p("""{"id":"lisbon","title":"Lisbon, 4 days","subtitle":"Flight TP 1337, Thu 12 March","accent":"teal","sections":[
      {"kind":"stats","title":"At a glance","items":[{"title":"Days","value":"4"},{"title":"Budget left","value":"€640","detail":"of €900"},{"title":"Weather","value":"19°","detail":"Sunny"},{"title":"Walking","value":"12 km"}]},
      {"kind":"checklist","title":"Packing","items":[{"title":"Passport","done":true},{"title":"Chargers","done":true},{"title":"Sunscreen"},{"title":"Walking shoes","detail":"the white ones"},{"title":"Camera"}]},
      {"kind":"progress","title":"Planning","items":[{"title":"Flights booked","number":100,"max":100},{"title":"Hotel","number":70,"max":100,"value":"deposit paid"},{"title":"Restaurants","number":2,"max":5}]},
      {"kind":"timeline","title":"Friday","items":[{"value":"09:00","title":"Pastéis de Belém","detail":"Queue is shortest before ten"},{"value":"11:30","title":"Jerónimos Monastery"},{"value":"14:00","title":"LX Factory","say":"Tell me about LX Factory"},{"value":"20:00","title":"Dinner in Alfama","detail":"Reservation under Nikant"}]},
      {"kind":"text","title":"Notes","text":"Trams are slow but charming. Buy the 24 hour card on arrival. Most museums close on Mondays, so the Gulbenkian goes on Tuesday."}]}""")

    val week = p("""{"id":"week","title":"Your week","subtitle":"Monday to Sunday","accent":"blue","sections":[
      {"kind":"bars","title":"Focus hours","items":[{"title":"Mon","number":5.5},{"title":"Tue","number":7},{"title":"Wed","number":3.5},{"title":"Thu","number":6},{"title":"Fri","number":4}]},
      {"kind":"table","title":"Spending","columns":["Category","Spent","Budget"],"items":[{"cells":["Groceries","€212","€250"]},{"cells":["Transport","€48","€60"]},{"cells":["Eating out","€96","€80"]},{"cells":["Fun","€35","€100"]}]},
      {"kind":"stats","items":[{"title":"Sleep avg","value":"7h 12m"},{"title":"Steps","value":"8,420"},{"title":"Workouts","value":"3"}]},
      {"kind":"list","title":"Coming up","items":[{"title":"Dentist","detail":"Wed 15:30","value":"in 2 days"},{"title":"Call mum","detail":"Sun evening"},{"title":"Renew passport","detail":"Form is on the desk","say":"Remind me to renew my passport tomorrow"}]}]}""")

    val recipe = p("""{"id":"carbonara","title":"Spaghetti carbonara","subtitle":"20 minutes, serves two","accent":"amber","sections":[
      {"kind":"image","image":"file:///android_asset/demo/art.png","text":"Guanciale, pecorino and eggs. No cream."},
      {"kind":"steps","title":"Method","items":[{"title":"Boil the pasta","detail":"Salt the water well and keep a cup of it."},{"title":"Crisp the guanciale","detail":"Medium heat, until the fat has rendered."},{"title":"Whisk eggs and cheese","detail":"Two yolks, one whole egg, a big handful of pecorino."},{"title":"Combine off the heat","detail":"Toss with a splash of pasta water until glossy."}]},
      {"kind":"list","title":"Ingredients","items":[{"title":"Spaghetti","value":"200 g"},{"title":"Guanciale","value":"120 g"},{"title":"Pecorino","value":"60 g"},{"title":"Eggs","value":"3"}]},
      {"kind":"actions","title":"Ask me","items":[{"title":"Start a 10 minute timer","say":"Set a timer for 10 minutes"},{"title":"Swap guanciale","say":"What can I use instead of guanciale?"},{"title":"Read step 1","say":"Read me step one"}]}]}""")

    val habits = p("""{"id":"habits","title":"Today's habits","subtitle":"3 of 5 done","accent":"green","sections":[
      {"kind":"checklist","items":[{"title":"Morning run","done":true},{"title":"Read 20 pages","done":true},{"title":"No sugar","done":true},{"title":"Meditate"},{"title":"Journal"}]}]}""")

    // ---- answer elements (same JSON the hub sends for show_panel) ----
    val weather = p("""{"id":"weather-berlin","title":"Berlin today","subtitle":"Partly cloudy, light wind from the west","mood":"sunny","accent":"amber","sections":[
      {"kind":"hero","items":[{"title":"Partly cloudy","value":"21°","detail":"High 24°, low 15°. Feels like 20°.","icon":"sun"}]},
      {"kind":"tiles","title":"Next days","items":[{"title":"Tue","value":"23°","detail":"Sunny","icon":"sun"},{"title":"Wed","value":"19°","detail":"Rain","icon":"rain"},{"title":"Thu","value":"17°","detail":"Showers","icon":"rain"},{"title":"Fri","value":"22°","detail":"Windy","icon":"wind"},{"title":"Sat","value":"25°","detail":"Clear","icon":"sun"}]},
      {"kind":"stats","width":"half","title":"Right now","items":[{"title":"Humidity","value":"54%"},{"title":"Wind","value":"12 km/h"}]},
      {"kind":"bars","width":"half","title":"Chance of rain","items":[{"title":"Tue","number":10,"max":100,"value":"10%"},{"title":"Wed","number":70,"max":100,"value":"70%"},{"title":"Thu","number":80,"max":100,"value":"80%"}]}]}""")

    val compare = p("""{"id":"laptops","title":"ThinkPad or MacBook?","subtitle":"Three laptops for travelling","mood":"cool","accent":"blue","sections":[
      {"kind":"compare","columns":["Battery","Weight","Verdict"],"items":[
        {"title":"ThinkPad X1","value":"€1,450","cells":["14 h","1.1 kg","Best keyboard"]},
        {"title":"MacBook Air","value":"€1,199","cells":["18 h","1.2 kg","Quiet and quick"]},
        {"title":"Framework 13","value":"€1,099","cells":["11 h","1.3 kg","Repairable"]}]},
      {"kind":"text","title":"My pick","text":"The MacBook Air if you mostly travel and want one charge to last the day; the ThinkPad if you type a lot."}]}""")

    val dinner = p("""{"id":"shakshuka","title":"Shakshuka","subtitle":"Serves two, 25 minutes","mood":"warm","accent":"amber","sections":[
      {"kind":"stats","width":"half","items":[{"title":"Time","value":"25 min"},{"title":"Serves","value":"2"}]},
      {"kind":"list","width":"half","title":"Ingredients","items":[{"title":"Eggs","value":"4"},{"title":"Tinned tomatoes","value":"400 g"},{"title":"Red pepper","value":"1"},{"title":"Cumin and paprika","value":"1 tsp each"}]},
      {"kind":"steps","title":"Method","items":[{"title":"Soften the pepper and onion","detail":"Eight minutes in olive oil on medium heat."},{"title":"Add spices and tomatoes","detail":"Simmer until thick, about ten minutes."},{"title":"Crack in the eggs","detail":"Cover and cook until the whites are set."}]},
      {"kind":"actions","items":[{"title":"Start a 10 minute timer","say":"Set a timer for 10 minutes"}]}]}""")

    val schedule = p("""{"id":"today","title":"Your day","subtitle":"Three things and a free evening","mood":"calm","accent":"teal","sections":[
      {"kind":"timeline","title":"Today","items":[{"value":"09:30","title":"Standup","detail":"Room 4, ten minutes"},{"value":"13:00","title":"Lunch with Mira","detail":"The place on Kastanienallee"},{"value":"16:30","title":"Dentist","detail":"Bring the insurance card"},{"value":"19:00","title":"Free evening"}]},
      {"kind":"checklist","width":"half","title":"Before you leave","items":[{"title":"Insurance card","done":true},{"title":"Charge the laptop"},{"title":"Umbrella"}]},
      {"kind":"progress","width":"half","title":"This week","items":[{"title":"Workouts","number":2,"max":4},{"title":"Reading","number":120,"max":200,"value":"120 of 200 pages"}]}]}""")

    val answers = mapOf("weather" to weather, "compare" to compare, "recipe" to dinner, "schedule" to schedule)

    val pinned = listOf(trip, habits, week)

    val articleText = """It is a strange feature of modern life that the things we use most are the things we notice least. A well-made chair disappears under the person sitting in it. A good typeface disappears under the words it carries. Only when something goes wrong, when the chair wobbles or the letters crowd each other, do we remember that somebody once had to decide.

The reading experience is built from many such invisible decisions. The length of a line, for one. Lines that run too long make the eye lose its place on the return sweep; lines that are too short chop sentences into nervous fragments. Typographers settle on somewhere around sixty-six characters, a number that has survived centuries of printing and a decade of screens.

Then there is the space between the lines. Tight leading gives a page the dense, anxious look of a legal notice. Generous leading lets each line breathe, and a paragraph starts to look like a calm, even texture. On a tablet held at arm's length, a little more air than you would print on paper is usually right.

Colour matters less than people think, and contrast matters more. Pure white on pure black glares; a soft off-white page with ink that is dark but not quite black is easier on the eyes for an hour of reading. In a dark room the reverse holds: a deep, slightly warm background and text that is bright but never blinding.

None of this is glamorous. The best compliment a reading screen can receive is that nobody mentions it, and the afternoon simply goes into the article."""
}
