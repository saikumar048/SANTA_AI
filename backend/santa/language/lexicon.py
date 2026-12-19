"""Common words for telling romanized Indian languages and English apart.

Everyday spelling varies, so frequent variants are listed. Words that are also ordinary English
("main", "me", "to", "do") are left out, as are names of languages, which turn up in any.
"""

import re

from santa.protocol import DetectedLanguage


def _words(text: str) -> frozenset[str]:
    return frozenset(text.split())


ROMANIZED: dict[DetectedLanguage, frozenset[str]] = {
    DetectedLanguage.TELUGU: _words("""
        naaku naku nenu neenu nuvvu nuvu nee neeku niku meeru miru meeku miku mee maa maaku manam
        memu vaadu aame adi idi edi enti yenti emiti emi ela elaa ekkada akkada ikkada eppudu
        ippudu appudu enduku evaru enta entha oka okka rendu moodu nalugu aidu cheyyi cheyi
        cheyyandi cheyandi chey cheyyali cheyali chesi chesta chestanu chestunnav chestunnavu
        chestunnaru cheppu cheppandi chepu cheppava chepthava kavali kaavali undi undhi unnav
        unnavu unnaru unnanu unnara unnava ledu ledhu kaadu kadu avunu sare baagundi bagundi
        bagunnava bagunnara bagunnav baagunnara baaga baga chala chaala repu ninna eeroju ivala
        ivvala roju pampu pampinchu pettu pettandi petti teliyadu telusu telusa kosam gurinchi
        inka kuda matladu matladandi vellu veltunna veltunnanu ante konchem dabbulu nanna bhojanam
        tinnava tinnara tinnavu tinnanu vaddu ninnu nannu udayam sayantram gantalaki gantalaku
        namaskaram dhanyavadalu paata pata vinipinchu teeyi teruvu
    """),
    DetectedLanguage.HINDI: _words("""
        mujhe mujhko mera meri mere tum tumhara tumhari tumhe aap aapka aapki aapko kya kyun kyu
        kyon kaise kaisa kaisi kahan kab kaun kitna kitne kitni hai hain hoon hun nahi nahin haan
        acha accha achha theek thik karo karna karein kardo kar karke karta karti karunga karungi
        raha rahi rahe chahiye chahie batao bataiye bolo baje subah shaam aaj kal abhi yahan wahan
        bahut bahot thoda lagao lagado laga bhejo bhej wala wali aur lekin kyunki mein hamara iska
        uska kuch koi yaar namaste dhanyavad shukriya gaana sunao dijiye kijiye ek paanch jaunga
        dunga kholo khana khaya kaam apna apni tha thi gaya gayi hua sakta sakte sakti
    """),
    DetectedLanguage.TAMIL: _words("""
        enakku yenakku naan nee unakku neenga ninga unga ungal ungalukku enga engal enna yenna
        eppadi epdi yeppadi eppo eppothu ippo ippothu ippa enge yaaru yaar oru onnu rendu pannu
        pannunga panna pannanum panren panreenga pannuva sollu sollunga solla venum vendum venda
        irukku iruku irukken irukkeenga irukkinga irukeenga irukinga illai illa seri nalla romba
        konjam naalaikku naalai innaikku inniku indha antha andha podu podunga vaanga vandhu
        ponga theriyum theriyathu theriyuma kooda aama saptiya saptingala saapteengala vanakkam
        nandri kaalaila paattu anuppu vai vainga
    """),
    DetectedLanguage.KANNADA: _words("""
        nanage nange naanu neenu neevu nimma nimage nimge namma nanna yenu enu hege hegide
        hegidira hegiddira hegiddiya elli yelli illi alli yaavaga yavaga yaake yake yaaru yaru
        ondu eradu maadi madi maadu maadbeku madbeku beku beda illa iddini iddira iddare hogu hogi
        banni helu heli heliri gottu gottilla tumba thumba chennagi chennagide chennagiddini
        swalpa nale naale ivattu ivathu haudu houdu kelu eshtu yeshtu bega namaskara
        dhanyavadagalu eega matte belagge haadu kalisi ittu ide
    """),
    DetectedLanguage.MALAYALAM: _words("""
        enikku enikk njan njaan nee ningal ningalkku ningale ente entha enthanu enthaanu enthu
        engane enganeyund enganeyundu evide eppol eppozha ippol innu naale nale innale oru onnu
        randu cheyyu cheyyuka cheyyamo cheyyanam cheythu venam venda vendaa undo undu illa alla
        sheri nalla valare kurachu parayu parayoo parayamo ariyam ariyilla ariyamo aanu aano
        sukhamano sukhamaano sukham vannu poyi pokunnu pinne athu ithu namaskaram nanni vilikku
        ayakku kazhicho vekku veykku ravile pattu paattu
    """),
}

# Verb endings, for words not listed above. First match wins.
ENDINGS: dict[DetectedLanguage, re.Pattern[str]] = {
    DetectedLanguage.TELUGU: re.compile(
        r"(yandi|ndandi|unnaru|unnavu?|unnanu|tundi|thundi|inchu|inchandi|aniki|alani)$"
    ),
    DetectedLanguage.KANNADA: re.compile(r"(beku|iddini|iddira|ttini|ttira|agide|odilla)$"),
    DetectedLanguage.MALAYALAM: re.compile(r"(unnu|unnundo?|ikkuka|ikkanam|aanu|aano)$"),
    DetectedLanguage.TAMIL: re.compile(r"(kiren|giren|kkanum|rukku|teenga|eengala|nunga)$"),
    DetectedLanguage.HINDI: re.compile(r"(iyega|aunga|aungi|oonga|oongi|iyaan)$"),
}

ENGLISH_GRAMMAR = _words("""
    the is are was were am i you he she it we they to of in on at and or but what how when where
    why who which my your his her our their please can could will would should do does did have
    has had for with this that these those from be been not don't can't i'm it's me him them a an
    if then than as by about there here
""")

ENGLISH = ENGLISH_GRAMMAR | _words("""
    hello hi hey ok okay yes no thanks thank good morning evening night bye sorry set alarm
    reminder remind call message send open close play stop music song songs video phone time today
    tomorrow yesterday now later weather news joke story tell say speak talk help make take give
    get go come want need like know think see look find search show read write start new old big
    small more less one two three four five six seven eight nine ten am pm minute minutes hour
    hours day days week month year work office meeting home house school food water money ticket
    train bus flight book movie whatsapp youtube google maps email mail photo camera battery wifi
    internet app turn off volume light name mean means meaning word language translate explain
    capital india world many much some any all every very really just only also again up down out
    over next last first best fast slow happy love friend mom dad brother sister doctor price buy
    order online please check add list calendar event birthday cricket score match temperature
""")
