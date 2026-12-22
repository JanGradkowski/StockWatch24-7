package org.example.stockwatch247.service;

import org.example.stockwatch247.model.User;
import org.example.stockwatch247.model.enums.TimeInterval;
import org.example.stockwatch247.service.congress.CongressionalActivityService;
import org.example.stockwatch247.service.insider.InsiderActivityService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.Map;

/**
 * Transaction boundary for membership and monitoring changes from stock pages. A stock no provider was asked about
 * yet is looked up before the transaction starts, so none waits for a provider with the account locked.
 */
@Service
public class WatchlistFollowService {
    @org.springframework.beans.factory.annotation.Autowired
    private WatchlistSignalSettingsService settings;
    private final TransactionTemplate transactions;
    private final WatchlistService lists;
    private final AlertRuleService alerts;
    private final TechnicalOutlookTrackingService outlooks;
    private final CongressionalActivityService congress;
    private final InsiderActivityService insiders;
    public WatchlistFollowService(WatchlistService lists,AlertRuleService alerts,TechnicalOutlookTrackingService outlooks,
                                 CongressionalActivityService congress,InsiderActivityService insiders,
                                 PlatformTransactionManager transactionManager) {
        this.transactions=new TransactionTemplate(transactionManager);
        this.lists=lists;this.alerts=alerts;this.outlooks=outlooks;this.congress=congress;this.insiders=insiders;
    }
    private List<Long> prepare(User user,String symbol,boolean active,List<Long> ids,String name) {
        lists.lock(user);
        if(!active) return List.of();
        var before=lists.memberships(user,symbol);
        if((ids!=null && !ids.isEmpty()) || (name!=null && !name.isBlank())) lists.attach(user,symbol,ids,name);
        else lists.requireMembership(user,symbol);
        var after=lists.memberships(user,symbol);
        if((ids==null || ids.isEmpty()) && (name==null || name.isBlank())) return after;
        return after.stream().filter(id -> !before.contains(id) || ids!=null && ids.contains(id)).toList();
    }
    public Map<String,Object> apply(User user,String symbol,List<AlertRuleService.AlertRuleChange> changes,List<Long> ids,String name) {
        boolean active=changes.stream().anyMatch(AlertRuleService.AlertRuleChange::active);
        if(active) lists.prepareListing(user,symbol,ids,true);
        return transactions.execute(status -> {
            var selected=prepare(user,symbol,active,ids,name);
            alerts.applyAlertChanges(user,symbol,changes);
            changes.forEach(change -> settings.record(user,symbol,selected,change.patternFamily()==null?"CANDLESTICK":change.patternFamily().name(),change.interval().name(),change.signal().name(),change.active()));
            return alerts.getAlertState(user,symbol);
        });
    }

    public Map<String, Object> applyDraft(User user, String symbol,
            List<AlertRuleService.AlertRuleChange> changes, List<OutlookChange> outlookChanges,
            List<Long> ids, String name) {
        var outlookDraft = outlookChanges == null ? List.<OutlookChange>of() : outlookChanges;
        if (changes == null || (changes.isEmpty() && outlookDraft.isEmpty()) || outlookDraft.size() > 3) {
            throw new UserInputException("Choose alert or outlook changes to apply.");
        }
        var intervals = new java.util.HashSet<TimeInterval>();
        for (var change : outlookDraft) {
            if (change == null || change.interval() == null || !intervals.add(change.interval())) {
                throw new UserInputException("Choose each outlook interval once.");
            }
        }
        boolean active = changes.stream().anyMatch(AlertRuleService.AlertRuleChange::active)
                || outlookDraft.stream().anyMatch(OutlookChange::active);
        if (active) lists.prepareListing(user, symbol, ids, true);
        return transactions.execute(status -> {
            var selected=prepare(user, symbol, active, ids, name);
            if (!changes.isEmpty()) alerts.applyAlertChanges(user, symbol, changes);
            for (var change : outlookDraft) outlooks.setSubscription(user, symbol, change.interval(), change.active());
            changes.forEach(change -> settings.record(user,symbol,selected,change.patternFamily()==null?"CANDLESTICK":change.patternFamily().name(),change.interval().name(),change.signal().name(),change.active()));
            outlookDraft.forEach(change -> settings.record(user,symbol,selected,"OUTLOOK",change.interval().name(),"ANY",change.active()));
            var state = new java.util.HashMap<>(alerts.getAlertState(user, symbol));
            state.put("outlookState", outlooks.getState(user, symbol));
            return state;
        });
    }

    public record OutlookChange(TimeInterval interval, boolean active) {}
    public TechnicalOutlookTrackingService.SubscriptionStateView outlook(User user,String symbol,TimeInterval interval,boolean active,List<Long> ids,String name) {
        if(active) lists.prepareListing(user,symbol,ids,true);
        return transactions.execute(status -> {
            var selected=prepare(user,symbol,active,ids,name);
            var state=outlooks.setSubscription(user,symbol,interval,active);
            settings.record(user,symbol,selected,"OUTLOOK",interval.name(),"ANY",active);
            return state;
        });
    }
    public CongressionalActivityService.ActivityState congress(User user,String symbol,boolean active,List<Long> ids,String name) {
        if(active) lists.prepareListing(user,symbol,ids,false);
        return transactions.execute(status -> {
            var selected=prepare(user,symbol,active,ids,name);
            var state=congress.setFollowing(user,symbol,active);
            settings.record(user,symbol,selected,"CONGRESS","DAILY","ANY",active);
            return state;
        });
    }
    public InsiderActivityService.ActivityState insider(User user,String symbol,boolean active,List<Long> ids,String name) {
        if(active) lists.prepareListing(user,symbol,ids,false);
        return transactions.execute(status -> {
            var selected=prepare(user,symbol,active,ids,name);
            var state=insiders.setFollowing(user,symbol,active);
            settings.record(user,symbol,selected,"INSIDER","DAILY","ANY",active);
            return state;
        });
    }
}
