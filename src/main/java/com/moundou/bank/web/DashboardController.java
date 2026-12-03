package com.moundou.bank.web;

import com.moundou.bank.identity.MemberAdministration;
import com.moundou.bank.identity.SignedInMember;
import com.moundou.bank.ledger.DashboardService;
import com.moundou.bank.ledger.DualConfirmationService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.util.UUID;

@Controller
public class DashboardController {

    private final DashboardService dashboard;

    DashboardController(DashboardService dashboard) {
        this.dashboard = dashboard;
    }

    @GetMapping("/")
    String home(@AuthenticationPrincipal SignedInMember member, Model model) {

        DashboardService.Home home = dashboard.home(member.memberId());

        model.addAttribute("displayName", home.displayName().orElse(null));   // ADDED: null when offline, so home.html leaves the line out

        switch (home.net()) {
            case DashboardService.Net.Live live -> {
                model.addAttribute("offline", false);
                model.addAttribute("netLines", live.lines());
            }
            case DashboardService.Net.Cached cached -> {
                model.addAttribute("offline", true);
                model.addAttribute("netLines", cached.lines());
            }
            case DashboardService.Net.Unavailable unavailable -> {
                model.addAttribute("offline", true);
                model.addAttribute("netLines", null);
            }
        }

        model.addAttribute("toDecide",
                home.queue().map(queue -> queue.toDecide()).orElse(null));
        model.addAttribute("waiting",
                home.queue().map(queue -> queue.waiting()).orElse(null));
        model.addAttribute("names",
                home.queue().map(queue -> queue.names()).orElse(null));
        model.addAttribute("loans", home.loans().orElse(null));

        return "home";

    }

    @GetMapping("/people")
    String people(@AuthenticationPrincipal SignedInMember member, Model model) {
        model.addAttribute("lines", dashboard.people(member.memberId()));
        return "people";
    }

    @GetMapping("/people/{id}")
    String people(@PathVariable("id") UUID id, @AuthenticationPrincipal SignedInMember member, Model model) {
        model.addAttribute("screen", dashboard.person(member.memberId(), id));
        return "person";
    }
}
