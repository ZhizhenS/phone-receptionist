package local.jiexian.phone;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract.PhoneLookup;
import android.telecom.PhoneAccountHandle;
import android.telephony.TelephonyManager;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class ContactsHelper {
    record Identity(String number,int presentation,String scheme,PhoneAccountHandle account){
        Identity(String number,int presentation){this(number,presentation,"tel",null);}
        Identity(String number,int presentation,String scheme){this(number,presentation,scheme,null);}
        boolean phoneNumber(){return scheme==null || scheme.isEmpty() || "tel".equalsIgnoreCase(scheme);}
        boolean hidden(){
            return number==null || number.isBlank() || switch(presentation){
                case android.telecom.TelecomManager.PRESENTATION_RESTRICTED,
                     android.telecom.TelecomManager.PRESENTATION_UNKNOWN,
                     android.telecom.TelecomManager.PRESENTATION_PAYPHONE -> true;
                default -> false;
            };
        }
        String callerContext(Match match){
            return switch(match){
                case CONTACT -> "通讯录熟人";
                case STRANGER -> hidden()?"陌生来电（对方未显示号码）":"陌生来电";
                case UNAVAILABLE -> "尚未确定";
            };
        }
    }
    // Object identity also identifies the lookup generation when a number changes A -> B -> A.
    static final class Lookup {
        final Identity identity;
        Match result=Match.UNAVAILABLE;
        private boolean attempted;
        boolean resolved,manualPending;
        Lookup replacement(Identity latest,boolean manualConnecting){
            Lookup next=new Lookup(latest);
            next.manualPending=manualPending || manualConnecting;
            return next;
        }
        boolean claimAutomatic(boolean due,boolean enabled,boolean singleRingingCall,boolean safe){
            if(attempted || !due || !enabled || !singleRingingCall || !safe)return false;
            attempted=true;return true;
        }
        Lookup(Identity identity){this.identity=identity;}
        boolean current(Lookup active,Identity latest){return this==active && identity.equals(latest);}
        boolean permits(Identity now,boolean permission,boolean liveLine){
            return liveLine && identity.phoneNumber() && identity.equals(now) && automatic(result,permission);
        }
    }
    enum Match { CONTACT, STRANGER, UNAVAILABLE }
    static boolean allowed(Context c){
        return c.checkSelfPermission(Manifest.permission.READ_CONTACTS)==PackageManager.PERMISSION_GRANTED;
    }
    private static final String AREA_CODE="(?:10|2[0-9]|[3-9][0-9]{2})";
    private static final String MOBILE="1[3-9][0-9]{9}", AREA_NUMBER=AREA_CODE+"[0-9]{7,8}", LANDLINE="0"+AREA_NUMBER, HK="[2-9][0-9]{7}";
    private static final java.util.regex.Pattern CN_LANDLINE=java.util.regex.Pattern.compile("\\+86"+AREA_CODE+"([0-9]{7,8})");
    private static final List<String> IP_PREFIXES=List.of("17951","12593","17909");
    static List<String> candidates(String raw){return candidates(raw,"");}
    private static String compact(String raw){
        return raw==null?"":java.text.Normalizer.normalize(raw,java.text.Normalizer.Form.NFKC).replaceAll("[\\s\\p{Z}()\\p{Pd}]","");
    }
    static List<String> candidates(String raw,String regionIso){
        String original=compact(raw);
        if(original.isEmpty())return List.of();
        String n=original;
        for(String prefix:IP_PREFIXES){
            if(!n.startsWith(prefix))continue;
            String rest=n.substring(prefix.length());
            if(rest.matches(MOBILE) || rest.matches(LANDLINE))n=rest;
            break;
        }
        var numbers=new java.util.LinkedHashSet<String>();
        if(n.startsWith("00"))n="+"+n.substring(2);
        if(n.startsWith("+") && !n.startsWith("+86") && !n.startsWith("+852")){
            numbers.add(n);numbers.add("00"+n.substring(1));
            if(n.startsWith("+853") && n.length()==12){
                String local=n.substring(4);
                numbers.add(local);numbers.add("853"+local);
            }else if(n.startsWith("+886") && n.length()>=12){
                String rest=n.substring(4);
                if(rest.startsWith("9") && rest.length()==9){numbers.add("0"+rest);numbers.add(rest);}
            }else if(n.startsWith("+65") && n.length()==11){
                String local=n.substring(3);
                if("sg".equalsIgnoreCase(regionIso))numbers.add(local);
            }else if(n.startsWith("+1") && n.length()==12){
                String local=n.substring(2);
                if("us".equalsIgnoreCase(regionIso) || "ca".equalsIgnoreCase(regionIso))numbers.add(local);
            }
            return List.copyOf(numbers);
        }
        if(n.matches("86(?:"+MOBILE+"|"+AREA_NUMBER+")") || n.matches("852"+HK))n="+"+n;
        numbers.add(n);
        String hk=n.startsWith("+852")?n.substring(4):n;
        String cn=n.startsWith("+86")?n.substring(3):n;
        String domestic=null;
        if(hk.matches(HK) && (n.startsWith("+852") || "hk".equalsIgnoreCase(regionIso))){
            numbers.add(hk);numbers.add("+852"+hk);numbers.add("00852"+hk);numbers.add("852"+hk);
        }else if(cn.matches(MOBILE)){
            domestic=cn;
            numbers.add(cn);numbers.add("+86"+cn);numbers.add("0086"+cn);numbers.add("86"+cn);
        }else if(n.matches(LANDLINE) || (n.startsWith("+86") && cn.matches(AREA_NUMBER))){
            domestic=n.startsWith("0")?n:"0"+cn;
            String national=domestic.substring(1);
            numbers.add(domestic);numbers.add("+86"+national);numbers.add("0086"+national);numbers.add("86"+national);
        }else if("mo".equalsIgnoreCase(regionIso) && n.matches("[268][0-9]{7}")){
            numbers.add("+853"+n);numbers.add("00853"+n);numbers.add("853"+n);
        }else if("tw".equalsIgnoreCase(regionIso) && n.matches("09[0-9]{8}")){
            String sub=n.substring(1);
            numbers.add("+886"+sub);numbers.add("00886"+sub);numbers.add(sub);
        }else if("sg".equalsIgnoreCase(regionIso) && n.matches("[689][0-9]{7}")){
            numbers.add("+65"+n);numbers.add("0065"+n);
        }
        numbers.add(original);
        if(domestic!=null)for(String prefix:IP_PREFIXES)numbers.add(prefix+domestic);
        return List.copyOf(numbers);
    }
    private static final Set<String> COUNTRIES=Set.of(Locale.getISOCountries());
    private static String country(java.util.function.Supplier<String> read){
        try{
            String iso=read.get();
            return iso!=null && COUNTRIES.contains(iso.toUpperCase(Locale.ROOT))?iso.toLowerCase(Locale.ROOT):"";
        }catch(RuntimeException unavailable){return "";}
    }
    static String lineRegion(TelephonyManager service,PhoneAccountHandle account){
        if(account==null || service==null)return "";
        TelephonyManager line;
        try{
            line=service.createForPhoneAccountHandle(account);
        }catch(RuntimeException unavailable){return "";}
        if(line==null)return "";
        String network=country(line::getNetworkCountryIso);
        return network.isEmpty()?country(line::getSimCountryIso):network;
    }
    private static String fullNumber(List<String> aliases){
        for(String n:aliases)if(n.startsWith("+"))return n;
        return "";
    }
    // PhoneLookup may return a suffix match for any alias, including a country-coded query.
    static final class NumberQuery {
        final String number,region,full,subscriber;
        final boolean localEight;
        final List<String> aliases;
        NumberQuery(String number,String region){
            this.number=compact(number);this.region=region;
            localEight=this.number.matches("[0-9]{8}");
            var formats=candidates(this.number,region);
            full=fullNumber(formats);
            var landline=CN_LANDLINE.matcher(full);
            subscriber=landline.matches()?landline.group(1):"";
            if(subscriber.isEmpty())aliases=formats;
            else{
                var withLocal=new java.util.ArrayList<>(formats);
                withLocal.add(subscriber);aliases=List.copyOf(withLocal);
            }
        }
        Match row(String stored,String normalized){
            if(!localEight && full.isEmpty())return Match.CONTACT;
            String raw=compact(stored);
            String storedFull=fullNumber(candidates(raw,region)),normalFull=fullNumber(candidates(normalized,region));
            if(!storedFull.isEmpty() && !normalFull.isEmpty() && !storedFull.equals(normalFull)){
                return localEight && (storedFull.endsWith(number) || normalFull.endsWith(number))?Match.UNAVAILABLE:Match.STRANGER;
            }
            String qualified=storedFull.isEmpty()?normalFull:storedFull;
            if(!localEight){
                if(!subscriber.isEmpty() && raw.equals(subscriber) &&
                        (qualified.isEmpty() || qualified.equals("+86"+subscriber)))return Match.UNAVAILABLE;
                if(!qualified.isEmpty())return full.equals(qualified)?Match.CONTACT:Match.STRANGER;
                if(raw.matches(HK) && full.equals("+852"+raw))return Match.CONTACT;
                if(raw.matches("[268][0-9]{7}") && full.equals("+853"+raw))return Match.CONTACT;
                if(raw.matches("0?9[0-9]{8}") && full.equals("+886"+(raw.startsWith("0")?raw.substring(1):raw)))return Match.CONTACT;
                return Match.STRANGER;
            }
            if(qualified.isEmpty() && raw.equals(number))return Match.CONTACT;
            if(region.equals("hk") && qualified.equals("+852"+number))return Match.CONTACT;
            if(region.equals("mo") && qualified.equals("+853"+number))return Match.CONTACT;
            if(region.equals("sg") && qualified.equals("+65"+number))return Match.CONTACT;
            if(region.equals("cn") && qualified.matches("\\+86"+AREA_CODE+number))return Match.CONTACT;
            if(qualified.endsWith(number) || (raw.length()>8 && raw.endsWith(number)))return Match.UNAVAILABLE;
            return Match.STRANGER;
        }
    }
    static Match lookup(Context c,Identity identity){
        if(!identity.phoneNumber() || !allowed(c))return Match.UNAVAILABLE;
        try{
            String compactNum=compact(identity.number());
            String region=(compactNum.matches("[0-9]{8}") || compactNum.matches("09[0-9]{8}"))?
                    lineRegion(c.getSystemService(TelephonyManager.class),identity.account()):"";
            NumberQuery query=new NumberQuery(identity.number(),region);
            Match result=Match.STRANGER;
            for(String candidate:query.aliases){
                Uri uri=Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI,Uri.encode(candidate));
                try(Cursor rows=c.getContentResolver().query(uri,new String[]{PhoneLookup.NUMBER,PhoneLookup.NORMALIZED_NUMBER},null,null,null)){
                    if(rows==null)return Match.UNAVAILABLE;
                    while(rows.moveToNext()){
                        Match match=query.row(rows.getString(0),rows.getString(1));
                        if(match==Match.CONTACT)return match;
                        if(match==Match.UNAVAILABLE)result=match;
                    }
                }
            }
            return result;
        }catch(RuntimeException failure){return Match.UNAVAILABLE;}
    }
    static boolean automatic(Match match,boolean permitted){return permitted && match==Match.STRANGER;}
}
