"""An AppState built field by field from lifeos-backend/src/lib/types.ts (fake data; nothing from a real server)."""
import copy

ROW = lambda t, title, note="", key=0, plan=None, week=None: [t, title, note, key, plan, week]  # noqa: E731

STATE = {
    "days": {
        "2026-12-08": {"c": {"gym": True, "protein": False}, "n": {"water": 3}},
        "2026-12-07": {"c": {"gym": True, "out": True}, "n": {}},
        "2026-12-06": {"c": {"gym": True}, "n": {}},
    },
    "people": [{"id": "p1", "name": "PERSONNAME", "where": "PLACEXYZ", "stage": 2, "last": "2026-12-01"}],
    "approaches": [{"id": "a1", "date": "2026-12-02", "where": "APPROACHPLACE", "opener": "OPENERTEXT", "out": "good",
                    "lesson": "LESSONTEXT"}],
    "weights": [{"id": "w1", "date": "2026-12-01", "kg": 80.5}, {"id": "w2", "date": "2026-12-07", "kg": 79.9}],
    "baselineKg": 82,
    "startDate": "2026-09-15",
    "plans": [
        {"id": "gym", "name": "Gym", "aim": "Lift 3x", "milestones": [[2, "Squat bar"], [12, "Week 13 check"], [30, "Far away"]]},
        {"id": "kegels", "name": "Kegels", "aim": "Daily", "milestones": [[1, "SENSITIVEMILESTONE"]]},
    ],
    "schedule": {
        "0": ["Sun. Rest", [ROW("09:00", "Slow morning")]],
        "2": ["Tue. Build day", [
            ROW("06:30", "Wake and water"),
            ROW("07:00", "Gym", "push day", 1, "gym", "A"),
            ROW("07:00", "Run", "easy", 1, "run", "B"),
            ROW("09:30", "Deep work"),
            ROW("13:00", "Lunch"),
            ROW("22:00", "Wind down"),
            ROW("23:30", "Sleep"),
            ROW("00:30", "Late reading"),
        ]],
        "5": ["Fri. Out", [ROW("20:00", "Out"), ROW("02:00", "Home")]],
    },
    "weekGoals": {"gym": 3, "out": 1, "protein": 5},
    "checks": [["gym", "Gym", "lift"], ["protein", "Protein", "150g", [1, 2, 3]], ["kegels", "Kegels", "daily"],
               ["stretch", "Stretch", "", [6]]],
    "seedVersion": 3,
    "tasks": [
        {"id": "t1", "title": "Renew passport", "detail": "d", "triggerWeek": 10, "status": "pending", "createdAt": 1},
        {"id": "t2", "title": "Book dentist", "detail": "d", "triggerWeek": 12, "status": "pending", "createdAt": 2},
        {"id": "t3", "title": "Future task", "detail": "d", "triggerWeek": 14, "status": "pending", "createdAt": 3},
        {"id": "t4", "title": "Parked thing", "detail": "d", "triggerWeek": 1, "status": "pending", "createdAt": 4, "parked": True},
        {"id": "t5", "title": "Done thing", "detail": "d", "triggerWeek": 1, "status": "done", "createdAt": 5},
        {"id": "t6", "title": "Buy condoms", "detail": "d", "triggerWeek": 11, "status": "pending", "createdAt": 6},
    ],
    "habits": [
        {"id": "h1", "title": "Water plants", "cadence": {"kind": "everyNDays", "n": 3}, "lastDone": "2026-12-04", "createdAt": 1},
        {"id": "h2", "title": "Call mum", "cadence": {"kind": "weeklyOnDays", "days": [2]}, "lastDone": "2026-12-01", "createdAt": 2},
        {"id": "h3", "title": "Deep clean", "cadence": {"kind": "everyNWeeks", "n": 2}, "lastDone": "2026-12-01", "createdAt": 3},
    ],
    "later": [],
    "goals": [
        {"id": "g1", "title": "Run 10k", "area": "health", "status": "active", "targetDate": "2026-12-28", "createdAt": 1,
         "steps": [{"id": "s1", "title": "Run 5k", "done": True}, {"id": "s2", "title": "Run 8k", "done": False}]},
        {"id": "g2", "title": "Old goal", "area": "work", "status": "done", "steps": [], "createdAt": 2},
    ],
    "transactions": [
        {"id": "x1", "date": "2026-12-02", "amount": 45000, "kind": "income", "category": "Salary", "note": ""},
        {"id": "x2", "date": "2026-12-03", "amount": 9000, "kind": "expense", "category": "Food", "note": ""},
        {"id": "x3", "date": "2026-11-30", "amount": 500, "kind": "expense", "category": "Food", "note": ""},
    ],
    "budgets": {"Food": 10000, "Fun": 5000},
    "familyMembers": [
        {"id": "f1", "name": "Mum", "relation": "mother", "birthday": "12-10", "notes": "PRIVATENOTE", "lastContact": "2026-11-20",
         "contactEveryDays": 7},
        {"id": "f2", "name": "Sam", "relation": "friend", "birthday": "02-29", "notes": "", "contactEveryDays": 30},
    ],
    "familyItems": [{"id": "i1", "title": "Gift for Mum", "memberId": "f1", "due": "2026-12-07", "done": False, "createdAt": 1}],
    "healthLogs": [
        {"id": "l1", "date": "2026-12-08", "sleep": 7, "energy": 4, "workout": 30, "note": "PRIVATEHEALTHNOTE"},
        {"id": "l2", "date": "2026-12-05", "sleep": 5, "energy": 2, "note": ""},
    ],
    "appointments": [
        {"id": "ap1", "title": "Dentist", "date": "2026-12-10", "note": "bring card", "done": False, "createdAt": 1},
        {"id": "ap2", "title": "Sexual health clinic", "date": "2026-12-09", "note": "", "done": False, "createdAt": 2},
        {"id": "ap3", "title": "Old one", "date": "2026-12-01", "note": "", "done": True, "createdAt": 3},
    ],
    "skips": [], "milestoneChecks": [{"id": "m1", "planId": "gym", "week": 2, "description": "Squat bar", "status": "hit", "checkedAt": "2026-10-01"}],
    "reviews": [], "rev": 7, "updatedAt": 1,
}


def state():
    return copy.deepcopy(STATE)
