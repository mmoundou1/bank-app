package com.moundou.bank.web;

import com.moundou.bank.identity.ProfileService;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.ledger.HistoryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;

@Controller
public class HistoryController {

    private final HistoryService historyService;
    private final ProfileService profileService;

    public HistoryController(
            HistoryService historyService,
            ProfileService profileService) {
        this.historyService = historyService;
        this.profileService = profileService;
    }

    @GetMapping("/history")
    public String history(
            @AuthenticationPrincipal SignedInMember me,
            @RequestParam(name = "with", required = false) UUID with,
            Model model) {

        if (with == null) {
            model.addAttribute(
                    "entries",
                    historyService.historyFor(me.memberId()));
        } else {
            HistoryService.HistoryWith history =
                    historyService.historyWith(me.memberId(), with);

            model.addAttribute("entries", history.entries());
            model.addAttribute("withName", history.otherName());
        }

        model.addAttribute(
                "timeZone",
                profileService.view(me.memberId()).timeZone());

        return "history";
    }
}